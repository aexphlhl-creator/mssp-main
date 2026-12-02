package com.mspportal.monitoring.service;

import com.mspportal.integrationcore.dto.MetricHistory;
import com.mspportal.integrationcore.dto.MetricSnapshot;
import com.mspportal.integrationcore.entity.ProviderResourceMapping;
import com.mspportal.integrationcore.exception.MetricHistoryTooLargeException;
import com.mspportal.integrationcore.provider.MonitoringProvider;
import com.mspportal.monitoring.service.MetricSliceWriter.Failure;
import com.mspportal.monitoring.service.MetricSliceWriter.Kind;
import com.mspportal.monitoring.service.MetricSliceWriter.Outcome;
import com.mspportal.monitoring.service.MetricSliceWriter.Slice;
import com.mspportal.monitoring.service.MetricSliceWriter.SliceFailedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Per-minute metric history of one connection's devices (docs/THIET_KE_METRIC_1_PHUT.md §7, §8). Phase 1 gives every
 * device its newest minutes; phase 2 fills the backlog of devices that are behind, oldest gap first. Provider calls
 * happen outside transactions; each slice is written and committed on its own by {@link MetricSliceWriter}.
 */
@Component
public class MetricHistorySync {

    private static final Logger log = LoggerFactory.getLogger(MetricHistorySync.class);
    static final Duration RECOMPUTE = Duration.ofMinutes(10);
    static final Duration MAX_BACKLOG = Duration.ofHours(24);
    static final Duration BACKFILL_PER_RUN = Duration.ofHours(2);
    static final Duration MAX_SLICE = Duration.ofHours(1);
    static final Duration MIN_PHASE2 = Duration.ofSeconds(10);
    // Providers start no request with less than this left (ZabbixClient); a failure that close to the deadline means "out of time"
    static final Duration PROVIDER_MIN_LEFT = Duration.ofSeconds(2);
    static final int HOSTS_PER_CALL = 20;

    public enum State { UPDATED, DEFERRED, FAILED }

    /** A failure worth a provider_errors row; type is METRICS, METRICS_SLICE_TOO_LARGE or METRICS_GAP_SKIPPED. */
    public record Problem(String type, String hostId, String message) {
    }

    /** Event counters of the run (§8): written once by the run's end, never inside a slice. */
    public static class Totals {
        public long rowsRead;
        public int lockRetries;
        public int lockFailures;
        public int timeoutRetries;
        public int timeoutFailures;
        public int backfillPending;
        public Instant oldestGapAt;
        public Instant phase1End;
    }

    /**
     * Each device's state from phase 1, the problems of both phases, the counters, and the devices skipped because they
     * back off after a minute too large to read, with when they are tried again (counted in no state, §7).
     */
    public record Result(Map<String, State> states, List<Problem> problems, Totals totals, Map<String, Instant> waiting,
                         boolean leaseLost) {
    }

    /**
     * The run's lease (§9): its token goes into every slice write, and {@code renewOrStop} runs after each provider call
     * and each slice, throwing LeaseLostException when the lease is gone. Between two renewals there is at most one
     * provider call or slice, each cut by its step's deadline (at most 0.85 C), so renewals stay within TTL / 2.
     */
    public record Lease(UUID token, Runnable renewOrStop) {
    }

    /** One device's work this run: where its cursor really is (may be null) and where the work starts. */
    private static final class Device {
        final ProviderResourceMapping mapping;
        final String host;
        final Instant start;
        Instant cursor;

        Device(ProviderResourceMapping mapping, Instant start) {
            this.mapping = mapping;
            this.host = mapping.getExternalResourceId();
            this.cursor = mapping.getMetricsSyncedUntil();
            this.start = start;
        }
    }

    /** What one run shares: who writes, until when, and what came out. */
    private record Run(MonitoringProvider provider, UUID connectionId, UUID runId, Lease lease, Instant m, Instant p1Start,
                       Instant phase1Deadline, Instant runDeadline, Map<String, State> states, List<Problem> problems, Totals totals) {
    }

    private final MetricSliceWriter writer;

    public MetricHistorySync(MetricSliceWriter writer) {
        this.writer = writer;
    }

    /**
     * Must run outside a transaction, with the connection's tenant set. A lost lease stops everything at once; what was
     * measured until then is still returned, so the end of the run can record it (§8).
     */
    public Result sync(MonitoringProvider provider, UUID connectionId, UUID runId, Lease lease, Collection<ProviderResourceMapping> mappings,
                       Duration p1Window, Instant phase1Deadline, Instant runDeadline) {
        Instant m = writer.currentMinute();
        Run run = new Run(provider, connectionId, runId, lease, m, m.minus(p1Window), phase1Deadline, runDeadline,
                new HashMap<>(), new ArrayList<>(), new Totals());
        Map<String, Instant> waiting = new HashMap<>();
        try {
            phases(run, mappings, waiting);
        } catch (LeaseLostException e) {
            log.warn("Metric history of connection {} stopped: {}", connectionId, e.getMessage());
            return new Result(run.states(), run.problems(), run.totals(), waiting, true);
        }
        return new Result(run.states(), run.problems(), run.totals(), waiting, false);
    }

    private void phases(Run run, Collection<ProviderResourceMapping> mappings, Map<String, Instant> waitingOut) {
        Instant m = run.m();
        Instant runDeadline = run.runDeadline();
        Instant floor = m.minus(MAX_BACKLOG);
        Instant now = Instant.now();
        List<Device> current = new ArrayList<>();
        List<Device> behind = new ArrayList<>();
        Map<String, Instant> waiting = backingOff(run, mappings, now);
        waitingOut.putAll(waiting);
        for (ProviderResourceMapping mapping : mappings) {
            if (waiting.containsKey(mapping.getExternalResourceId())) {
                continue;
            }
            Instant cursor = mapping.getMetricsSyncedUntil();
            if (cursor != null && cursor.isBefore(floor)) {
                run.problems().add(new Problem("METRICS_GAP_SKIPPED", mapping.getExternalResourceId(),
                        "History before " + floor + " was not filled: the device was " + Duration.between(cursor, m).toHours()
                                + " h behind, more than " + MAX_BACKLOG.toHours() + " h (skipped [" + cursor + ", " + floor + "))"));
            }
            Device device = new Device(mapping, cursor == null || cursor.isBefore(floor) ? floor : cursor);
            (device.start.isBefore(run.p1Start()) ? behind : current).add(device);
        }

        // Phase 1: devices up to date advance to M; devices behind only refresh the minutes near M (§8)
        Map<Instant, List<Device>> byStart = new TreeMap<>();
        current.forEach(d -> byStart.computeIfAbsent(d.start, k -> new ArrayList<>()).add(d));
        byStart.forEach((start, devices) -> phase1(run, devices, start.minus(RECOMPUTE), Kind.ADVANCE));
        phase1(run, behind, run.p1Start(), Kind.REFRESH_ONLY);
        run.totals().phase1End = Instant.now();

        // Phase 2: backlog, oldest gap first, up to BACKFILL_PER_RUN each, never after the run's deadline
        behind.sort(Comparator.comparing(d -> d.start));
        for (Device device : behind) {
            if (Instant.now().plus(MIN_PHASE2).isAfter(runDeadline)) {
                break;
            }
            if (run.states().get(device.host) == State.UPDATED) {
                advance(run, device, device.start, min(m, device.start.plus(BACKFILL_PER_RUN)), false, runDeadline);
            }
        }
        for (Device device : behind) {
            Instant reached = device.cursor == null || device.cursor.isBefore(device.start) ? device.start : device.cursor;
            if (reached.isBefore(run.p1Start())) {
                run.totals().backfillPending++;
                if (run.totals().oldestGapAt == null || reached.isBefore(run.totals().oldestGapAt)) {
                    run.totals().oldestGapAt = reached;
                }
            }
        }
    }

    /** A provider call followed by the lease renewal §9 asks for, also when the call failed. */
    private static <T> T provider(Run run, Supplier<T> call) {
        try {
            return call.get();
        } finally {
            run.lease().renewOrStop().run();
        }
    }

    /**
     * Devices still backing off (§7), unless their item set changed since the failure: one item.get for all of them,
     * and a changed fingerprint resets the back-off so the device is tried in this run.
     */
    private Map<String, Instant> backingOff(Run run, Collection<ProviderResourceMapping> mappings, Instant now) {
        List<ProviderResourceMapping> waiting = mappings.stream()
                .filter(m -> m.getMetricsRetryAfter() != null && m.getMetricsRetryAfter().isAfter(now)).toList();
        if (waiting.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> fingerprints = Map.of();
        try {
            fingerprints = provider(run, () -> run.provider().getMetricItemFingerprints(run.connectionId(),
                    waiting.stream().map(ProviderResourceMapping::getExternalResourceId).toList(), run.phase1Deadline()));
        } catch (LeaseLostException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("Item set check of {} backing-off devices failed, they keep waiting: {}", waiting.size(), e.getMessage());
        }
        Map<String, Instant> stillWaiting = new HashMap<>();
        for (ProviderResourceMapping mapping : waiting) {
            Long fingerprint = fingerprints.get(mapping.getExternalResourceId());
            if (fingerprint != null && !fingerprint.equals(mapping.getMetricsItemsFingerprint())) {
                log.info("Item set of host {} changed while backing off: trying it again now", mapping.getExternalResourceId());
                writer.resetMetricsBackoff(mapping.getId(), run.lease().token());
            } else {
                stillWaiting.put(mapping.getExternalResourceId(), mapping.getMetricsRetryAfter());
            }
        }
        return stillWaiting;
    }

    /** Phase 1 for devices that read the same range: shared provider calls, one slice per device. */
    private void phase1(Run run, List<Device> devices, Instant readFrom, Kind kind) {
        for (int i = 0; i < devices.size(); i += HOSTS_PER_CALL) {
            phase1Call(run, devices.subList(i, Math.min(i + HOSTS_PER_CALL, devices.size())), readFrom, kind);
        }
    }

    private void phase1Call(Run run, List<Device> devices, Instant readFrom, Kind kind) {
        MetricHistory history;
        try {
            // up to now, not M: the current minute is written too and rewritten next run (§7)
            history = provider(run, () -> run.provider().getMetricHistory(run.connectionId(), devices.stream().map(d -> d.host).toList(),
                    readFrom, Instant.now(), run.phase1Deadline(), rows -> run.totals().rowsRead += rows));
        } catch (LeaseLostException e) {
            throw e;
        } catch (MetricHistoryTooLargeException e) {
            if (devices.size() > 1) {
                int half = devices.size() / 2;
                phase1Call(run, devices.subList(0, half), readFrom, kind);
                phase1Call(run, devices.subList(half, devices.size()), readFrom, kind);
            } else if (kind == Kind.ADVANCE) {
                Device device = devices.get(0);
                advance(run, device, device.start, run.m(), true, run.phase1Deadline()); // halves the time instead
            } else {
                tooLarge(run, devices.get(0), run.p1Start(), e, true);
            }
            return;
        } catch (RuntimeException e) {
            devices.forEach(d -> providerFailed(run, d, e, run.phase1Deadline(), true));
            return;
        }
        for (Device device : devices) {
            List<MetricSnapshot> snapshots = history.snapshotsByResource().getOrDefault(device.host, List.of());
            Slice slice = kind == Kind.ADVANCE
                    ? new Slice(run.connectionId(), device.host, device.mapping.getInternalResourceId(), run.runId(), Kind.ADVANCE,
                            device.start, run.m(), device.cursor, snapshots, true)
                    : new Slice(run.connectionId(), device.host, device.mapping.getInternalResourceId(), run.runId(), Kind.REFRESH_ONLY,
                            run.p1Start(), run.m(), null, snapshots, true);
            if (write(run, device, slice, true)) {
                run.states().put(device.host, State.UPDATED);
            }
        }
    }

    /**
     * ADVANCE slices of at most an hour over [a, end), each committed before the next is read; the first one also
     * rewrites the recompute range. A slice too large to read is halved, down to one minute. Stops at the first failure.
     */
    private void advance(Run run, Device device, Instant a, Instant end, boolean phase1, Instant deadline) {
        boolean first = true;
        do {
            Instant b = min(a.plus(MAX_SLICE), end);
            MetricHistory history;
            while (true) {
                Instant readTo = phase1 && b.equals(end) ? Instant.now() : b; // phase 1 also writes the current minute
                try {
                    Instant readFrom = first ? a.minus(RECOMPUTE) : a;
                    history = provider(run, () -> run.provider().getMetricHistory(run.connectionId(), List.of(device.host),
                            readFrom, readTo, deadline, rows -> run.totals().rowsRead += rows));
                    break;
                } catch (LeaseLostException e) {
                    throw e;
                } catch (MetricHistoryTooLargeException e) {
                    long minutes = Duration.between(a, b).toMinutes();
                    if (minutes <= 1) {
                        tooLarge(run, device, a, e, phase1);
                        return;
                    }
                    b = a.plus(Duration.ofMinutes(minutes / 2));
                } catch (RuntimeException e) {
                    providerFailed(run, device, e, deadline, phase1);
                    return;
                }
            }
            Slice slice = new Slice(run.connectionId(), device.host, device.mapping.getInternalResourceId(), run.runId(), Kind.ADVANCE,
                    a, b, device.cursor, history.snapshotsByResource().getOrDefault(device.host, List.of()), phase1);
            if (!write(run, device, slice, phase1)) {
                return;
            }
            device.cursor = b; // the next slice expects exactly what this one committed
            a = b;
            first = false;
        } while (a.isBefore(end));
        if (phase1) {
            run.states().put(device.host, State.UPDATED);
        }
    }

    /** Commits one slice; the device's state only follows phase 1 (§8). */
    private boolean write(Run run, Device device, Slice slice, boolean phase1) {
        boolean written = false;
        try {
            Outcome outcome = writer.write(slice, run.runDeadline(), run.lease().token());
            run.totals().lockRetries += outcome.lockRetries();
            run.totals().timeoutRetries += outcome.timeoutRetries();
            written = true;
        } catch (SliceFailedException e) {
            if (e.getFailure() == Failure.LEASE_LOST) {
                throw new LeaseLostException("slice write refused: " + e.getMessage()); // rolled back, cursor unchanged
            }
            run.totals().lockRetries += e.getLockRetries();
            run.totals().timeoutRetries += e.getTimeoutRetries();
            if (e.getFailure() == Failure.LOCK_CONFLICT) {
                run.totals().lockFailures++;
            } else if (e.getFailure() == Failure.TX_DEADLINE && !e.isDeferred()) {
                run.totals().timeoutFailures++;
            }
            if (e.isDeferred()) {
                if (phase1) run.states().put(device.host, State.DEFERRED);
            } else {
                if (phase1) run.states().put(device.host, State.FAILED);
                run.problems().add(new Problem("METRICS", device.host, told("Metric slice", device.host, e)));
            }
        }
        run.lease().renewOrStop().run();
        return written;
    }

    /** A provider call that failed this close to its deadline was cut by it (PHASE_DEADLINE): out of time, not failed. */
    public static boolean outOfTime(Instant deadline) {
        return Instant.now().plus(PROVIDER_MIN_LEFT).isAfter(deadline);
    }

    private void providerFailed(Run run, Device device, RuntimeException e, Instant deadline, boolean phase1) {
        if (outOfTime(deadline)) {
            if (phase1) run.states().put(device.host, State.DEFERRED); // PHASE_DEADLINE: out of time, not failed
            return;
        }
        if (phase1) run.states().put(device.host, State.FAILED);
        run.problems().add(new Problem("METRICS", device.host, "History read failed: " + told("History read", device.host, e)));
    }

    /**
     * What a device's failure says, logged once. Ours as written; one from the database or a bug only by its class,
     * SQLSTATE and a ref (LS-13): its text may hold SQL, tables or code, and a device's data detail is shown to customers.
     */
    private static String told(String what, String host, RuntimeException e) {
        String kind = MonitoringSyncService.hiddenKind(e);
        if (kind == null) {
            log.warn("{} of host {} failed: {}", what, host, e.getMessage());
            return e.getMessage();
        }
        String ref = com.mspportal.common.exception.ErrorRef.next();
        log.warn("{} of host {} failed, ref={}: {}", what, host, ref, e.getMessage(), e);
        String told = kind.toLowerCase() + " (ref " + ref + ")";
        return e instanceof SliceFailedException f
                ? f.getFailure() + (f.getSqlState() != null ? " (SQLSTATE " + f.getSqlState() + ")" : "") + ": " + told : told;
    }

    /**
     * A single minute that still holds too much history is a configuration error: report it and back off to the next
     * level (§7), keeping the item set's fingerprint so a changed item set is tried again at once.
     */
    private void tooLarge(Run run, Device device, Instant minute, MetricHistoryTooLargeException e, boolean phase1) {
        if (phase1) run.states().put(device.host, State.FAILED);
        run.problems().add(new Problem("METRICS_SLICE_TOO_LARGE", device.host,
                "Minute " + minute + " has more history than one slice may hold: " + e.getMessage()));
        Long fingerprint = null;
        try {
            fingerprint = provider(run, () -> run.provider().getMetricItemFingerprints(run.connectionId(), List.of(device.host),
                    run.runDeadline())).get(device.host);
        } catch (LeaseLostException lost) {
            throw lost;
        } catch (RuntimeException fingerprintFailed) {
            log.warn("Item set of host {} could not be read for its back-off: {}", device.host, fingerprintFailed.getMessage());
        }
        writer.backOffMetrics(device.mapping.getId(), fingerprint, run.lease().token());
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }
}
