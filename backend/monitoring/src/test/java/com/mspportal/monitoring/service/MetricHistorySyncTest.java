package com.mspportal.monitoring.service;

import com.mspportal.integrationcore.dto.MetricHistory;
import com.mspportal.integrationcore.dto.MetricSnapshot;
import com.mspportal.integrationcore.entity.ProviderResourceMapping;
import com.mspportal.integrationcore.exception.MetricHistoryTooLargeException;
import com.mspportal.integrationcore.provider.MonitoringProvider;
import com.mspportal.monitoring.service.MetricHistorySync.State;
import com.mspportal.monitoring.service.MetricSliceWriter.Failure;
import com.mspportal.monitoring.service.MetricSliceWriter.Kind;
import com.mspportal.monitoring.service.MetricSliceWriter.Outcome;
import com.mspportal.monitoring.service.MetricSliceWriter.Slice;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Phases, slices and cursor expectations of docs/THIET_KE_METRIC_1_PHUT.md §7, §8, without a database or a provider. */
class MetricHistorySyncTest {

    private static final Instant M = Instant.parse("2026-10-16T12:00:00Z");
    private static final Duration P1 = Duration.ofMinutes(15);

    /** Records slices instead of writing; failures can be planned per host. */
    static class FakeWriter extends MetricSliceWriter {
        final List<Slice> slices = new ArrayList<>();
        final Map<String, MetricSliceWriter.SliceFailedException> failFor = new HashMap<>();
        final Map<UUID, Long> backOff = new HashMap<>();
        final List<UUID> reset = new ArrayList<>();
        boolean backOffLeaseLost; // the back-off writes are fenced too (§9): set, they find the lease gone

        FakeWriter() {
            super(null, null);
        }

        @Override
        public Instant currentMinute() {
            return M;
        }

        @Override
        public void backOffMetrics(UUID mappingId, Long itemsFingerprint, UUID leaseToken) {
            if (backOffLeaseLost) throw new LeaseLostException("lease taken");
            backOff.put(mappingId, itemsFingerprint);
        }

        @Override
        public void resetMetricsBackoff(UUID mappingId, UUID leaseToken) {
            if (backOffLeaseLost) throw new LeaseLostException("lease taken");
            reset.add(mappingId);
        }

        final List<UUID> tokens = new ArrayList<>();

        @Override
        public Outcome write(Slice slice, Instant runDeadline, UUID leaseToken) {
            tokens.add(leaseToken);
            slices.add(slice);
            if (failFor.containsKey(slice.hostId())) {
                throw failFor.get(slice.hostId());
            }
            return new Outcome(slice.snapshots().size(), 0, 0, 0, 0, 0, 0, 0);
        }
    }

    /** Remembers each history call; answers one snapshot per call unless told otherwise. */
    static class FakeProvider implements MonitoringProvider {
        record Call(List<String> hosts, Instant from, Instant to) { }
        final List<Call> calls = new ArrayList<>();
        Function<Call, RuntimeException> fail = call -> null;
        final Map<String, Long> fingerprints = new HashMap<>();

        public MetricHistory getMetricHistory(UUID connectionId, Collection<String> hosts, Instant from, Instant to, Instant deadline,
                                              LongConsumer rowsRead) {
            Call call = new Call(List.copyOf(hosts), from, to);
            calls.add(call);
            rowsRead.accept(10); // read before anything can fail
            RuntimeException failure = fail.apply(call);
            if (failure != null) {
                throw failure;
            }
            Map<String, List<MetricSnapshot>> snapshots = new HashMap<>();
            hosts.forEach(h -> snapshots.put(h, List.of(new MetricSnapshot(from, from, List.of(), 1, 1, 1))));
            return new MetricHistory(snapshots);
        }

        public Map<String, Long> getMetricItemFingerprints(UUID connectionId, Collection<String> hosts, Instant deadline) {
            Map<String, Long> result = new HashMap<>();
            hosts.stream().filter(fingerprints::containsKey).forEach(h -> result.put(h, fingerprints.get(h)));
            return result;
        }

        public String getProviderName() { return "FAKE"; }
        public boolean testConnection() { return true; }
        public List<Object> getSites() { return List.of(); }
        public List<Object> getDevices() { return List.of(); }
        public List<Object> getMetrics() { return List.of(); }
        public List<Object> getAlerts() { return List.of(); }
        public Object getSummary() { return Map.of(); }
    }

    private final FakeWriter writer = new FakeWriter();
    private final FakeProvider provider = new FakeProvider();
    private final MetricHistorySync sync = new MetricHistorySync(writer);
    private final UUID token = UUID.randomUUID();
    private int renewals;
    private boolean leaseGone;
    private final MetricHistorySync.Lease lease = new MetricHistorySync.Lease(token, () -> {
        renewals++;
        if (leaseGone) throw new LeaseLostException("lease lost");
    });

    private static ProviderResourceMapping mapping(String host, Instant cursor) {
        ProviderResourceMapping m = new ProviderResourceMapping();
        m.setId(UUID.randomUUID());
        m.setExternalResourceId(host);
        m.setInternalResourceId(UUID.randomUUID());
        m.setMetricsSyncedUntil(cursor);
        return m;
    }

    private MetricHistorySync.Result run(ProviderResourceMapping... mappings) {
        Instant far = Instant.now().plusSeconds(600);
        return sync.sync(provider, UUID.randomUUID(), UUID.randomUUID(), lease, List.of(mappings), P1, far, far);
    }

    @Test
    void upToDateDevicesShareOneCallAndAdvanceToM() {
        Instant cursor = M.minus(Duration.ofMinutes(5));
        MetricHistorySync.Result result = run(mapping("a", cursor), mapping("b", cursor));

        assertEquals(1, provider.calls.size(), "same range: one call for both hosts");
        assertEquals(List.of("a", "b"), provider.calls.get(0).hosts());
        assertEquals(cursor.minus(Duration.ofMinutes(10)), provider.calls.get(0).from(), "the recompute range is read too");
        assertTrue(provider.calls.get(0).to().isAfter(M), "read up to now, so the current minute is written");
        assertEquals(2, writer.slices.size());
        Slice slice = writer.slices.get(0);
        assertEquals(Kind.ADVANCE, slice.kind());
        assertEquals(cursor, slice.from());
        assertEquals(M, slice.to());
        assertEquals(cursor, slice.expected());
        assertTrue(slice.phase1());
        assertEquals(Map.of("a", State.UPDATED, "b", State.UPDATED), result.states());
        assertEquals(0, result.totals().backfillPending);
        assertEquals(10, result.totals().rowsRead);
    }

    /** "Backend off for 15 minutes" (§13): still within the phase 1 window, so one ADVANCE slice catches up. */
    @Test
    void fifteenMinutesBehindIsCaughtUpInPhaseOneSixteenIsBacklog() {
        run(mapping("off15", M.minus(Duration.ofMinutes(15))));
        assertEquals(1, writer.slices.size());
        assertEquals(Kind.ADVANCE, writer.slices.get(0).kind());
        assertEquals(M.minus(Duration.ofMinutes(25)), provider.calls.get(0).from());

        writer.slices.clear();
        provider.calls.clear();
        MetricHistorySync.Result result = run(mapping("off16", M.minus(Duration.ofMinutes(16))));
        assertEquals(List.of(Kind.REFRESH_ONLY, Kind.ADVANCE), writer.slices.stream().map(Slice::kind).toList());
        assertEquals(M.minus(Duration.ofMinutes(16)), writer.slices.get(1).from());
        assertEquals(M, writer.slices.get(1).to(), "16 minutes of backlog fit in one backfill slice");
        assertEquals(0, result.totals().backfillPending);
    }

    @Test
    void newDeviceRefreshesNowThenBackfillsFromTwentyFourHoursAgoInHourSlices() {
        MetricHistorySync.Result result = run(mapping("new", null));

        Slice refresh = writer.slices.get(0);
        assertEquals(Kind.REFRESH_ONLY, refresh.kind());
        assertEquals(M.minus(P1), refresh.from());
        Instant floor = M.minus(Duration.ofHours(24));
        assertEquals(3, writer.slices.size(), "refresh + two backfill slices of one hour (2 h per run)");
        Slice first = writer.slices.get(1);
        Slice second = writer.slices.get(2);
        assertEquals(List.of(floor, floor.plus(Duration.ofHours(1))), List.of(first.from(), first.to()));
        assertNull(first.expected(), "the real cursor, even though work starts at M - 24h");
        assertEquals(floor.minus(Duration.ofMinutes(10)), provider.calls.get(1).from(), "only the first slice re-reads the recompute range");
        assertEquals(first.to(), second.expected(), "slice k expects what slice k-1 committed");
        assertEquals(second.from(), provider.calls.get(2).from());
        assertTrue(!first.phase1() && !second.phase1(), "backfill does not measure lag");
        assertEquals(State.UPDATED, result.states().get("new"));
        assertEquals(1, result.totals().backfillPending);
        assertEquals(floor.plus(Duration.ofHours(2)), result.totals().oldestGapAt);
    }

    @Test
    void aGapOlderThanADayIsSkippedAndReported() {
        Instant old = M.minus(Duration.ofDays(3));
        MetricHistorySync.Result result = run(mapping("old", old));

        assertEquals(old, writer.slices.get(1).expected());
        assertEquals(M.minus(Duration.ofHours(24)), writer.slices.get(1).from());
        assertEquals("METRICS_GAP_SKIPPED", result.problems().get(0).type());
    }

    @Test
    void aSliceTooLargeIsHalvedAndAMinuteTooLargeBacksOff() {
        provider.fail = call -> call.hosts().size() == 1 && Duration.between(call.from(), call.to()).toMinutes() > 40
                && call.to().isBefore(M) ? new MetricHistoryTooLargeException("too many rows") : null;
        run(mapping("big", M.minus(Duration.ofHours(3))));

        Slice firstBackfill = writer.slices.get(1);
        assertEquals(Duration.ofMinutes(30), Duration.between(firstBackfill.from(), firstBackfill.to()), "1 h halved once");

        provider.calls.clear();
        writer.slices.clear();
        provider.fail = call -> call.to().isBefore(M) ? new MetricHistoryTooLargeException("too many rows") : null;
        ProviderResourceMapping stuck = mapping("stuck", M.minus(Duration.ofHours(3)));
        provider.fingerprints.put("stuck", 42L);
        MetricHistorySync.Result result = run(stuck);

        assertEquals(1, writer.slices.size(), "only the refresh; the backlog stops at the minute it cannot read");
        assertEquals("METRICS_SLICE_TOO_LARGE", result.problems().get(0).type());
        assertEquals(42L, writer.backOff.get(stuck.getId()), "backs off to the next level, keeping the item set's fingerprint");
    }

    private static ProviderResourceMapping waiting(String host, Long fingerprint) {
        ProviderResourceMapping m = mapping(host, M.minus(Duration.ofMinutes(5)));
        m.setMetricsRetryAfter(Instant.now().plusSeconds(600));
        m.setMetricsRetryMinutes(10);
        m.setMetricsItemsFingerprint(fingerprint);
        return m;
    }

    /** §7: a device backing off is skipped in both phases and counted in no state; the run reports until when. */
    @Test
    void aDeviceBackingOffIsSkippedAndCountedNowhere() {
        provider.fingerprints.put("slow", 7L); // same item set as when it failed
        ProviderResourceMapping slow = waiting("slow", 7L);

        MetricHistorySync.Result result = run(slow, mapping("ok", M.minus(Duration.ofMinutes(5))));

        assertEquals(Map.of("ok", State.UPDATED), result.states());
        assertEquals(Map.of("slow", slow.getMetricsRetryAfter()), result.waiting());
        assertTrue(writer.slices.stream().noneMatch(s -> s.hostId().equals("slow")));
        assertTrue(writer.reset.isEmpty());
    }

    @Test
    void aChangedItemSetEndsTheBackOffAtOnce() {
        provider.fingerprints.put("slow", 8L); // a template was changed since the failure
        ProviderResourceMapping slow = waiting("slow", 7L);

        MetricHistorySync.Result result = run(slow);

        assertEquals(List.of(slow.getId()), writer.reset);
        assertTrue(result.waiting().isEmpty());
        assertEquals(State.UPDATED, result.states().get("slow"), "tried in this run");
    }

    @Test
    void rowsOfAFailedReadAreCountedToo() {
        provider.fail = call -> new IllegalStateException("history.get failed after reading");

        MetricHistorySync.Result result = run(mapping("a", M.minus(Duration.ofMinutes(5))));

        assertEquals(10, result.totals().rowsRead, "§8: rows read count, also when the read then fails");
    }

    /** §9: every slice carries the lease token, and the lease is renewed after each provider call and each slice. */
    @Test
    void everySliceCarriesTheTokenAndRenewalsFollowEachCallAndSlice() {
        run(mapping("a", M.minus(Duration.ofMinutes(5))), mapping("b", M.minus(Duration.ofMinutes(5))));

        assertEquals(List.of(token, token), writer.tokens);
        assertEquals(3, renewals, "one shared provider call + two slices");
    }

    @Test
    void aLostLeaseStopsEverythingAndKeepsWhatWasMeasured() {
        leaseGone = true;

        MetricHistorySync.Result result = run(mapping("a", M.minus(Duration.ofMinutes(5))), mapping("b", M.minus(Duration.ofMinutes(5))));

        assertTrue(result.leaseLost());
        assertTrue(writer.slices.isEmpty(), "the renewal after the provider call failed: nothing was written");
        assertEquals(10, result.totals().rowsRead, "what was read is still reported");
    }

    @Test
    void aSliceRefusedForTheLeaseStopsEverything() {
        writer.failFor.put("a", new MetricSliceWriter.SliceFailedException(Failure.LEASE_LOST, null, "lease taken", null, false, 0, 0));

        MetricHistorySync.Result result = run(mapping("a", M.minus(Duration.ofMinutes(5))), mapping("b", M.minus(Duration.ofMinutes(5))));

        assertTrue(result.leaseLost());
        assertEquals(1, writer.slices.size(), "b is not written after a's slice was refused");
        assertTrue(result.problems().isEmpty(), "a lost lease is not a device failure");
    }

    @Test
    void aBackOffRefusedForTheLeaseStopsEverything() {
        provider.fail = call -> call.to().isBefore(M) ? new MetricHistoryTooLargeException("too many rows") : null;
        writer.backOffLeaseLost = true;

        MetricHistorySync.Result result = run(mapping("stuck", M.minus(Duration.ofHours(3))), mapping("next", M.minus(Duration.ofHours(4))));

        assertTrue(result.leaseLost(), "not taken for a device failure and carried on");
        assertTrue(writer.backOff.isEmpty());
        assertTrue(writer.slices.stream().noneMatch(s -> !s.phase1() && s.hostId().equals("next")), "no backlog written after it");
    }

    @Test
    void aBackOffResetRefusedForTheLeaseStopsEverything() {
        provider.fingerprints.put("slow", 8L); // the item set changed: the back-off would be reset
        writer.backOffLeaseLost = true;

        MetricHistorySync.Result result = run(waiting("slow", 7L), mapping("ok", M.minus(Duration.ofMinutes(5))));

        assertTrue(result.leaseLost());
        assertTrue(writer.reset.isEmpty());
        assertTrue(writer.slices.isEmpty(), "nothing was written once the lease was found gone");
    }

    @Test
    void groupTooLargeIsSplitByHosts() {
        provider.fail = call -> call.hosts().size() > 1 ? new MetricHistoryTooLargeException("too many rows") : null;
        Instant cursor = M.minus(Duration.ofMinutes(5));

        run(mapping("a", cursor), mapping("b", cursor), mapping("c", cursor));

        assertEquals(3, writer.slices.size());
        assertTrue(provider.calls.stream().skip(1).allMatch(c -> c.hosts().size() == 1 || c.hosts().size() == 2));
    }

    @Test
    void failedSliceFailsTheDeviceAndAFailedReadNearTheDeadlineDefersIt() {
        Instant cursor = M.minus(Duration.ofMinutes(5));
        writer.failFor.put("a", new MetricSliceWriter.SliceFailedException(Failure.OWNERSHIP_LOST, null, "gone", null, false, 0, 0));
        MetricHistorySync.Result failed = run(mapping("a", cursor), mapping("b", cursor));
        assertEquals(State.FAILED, failed.states().get("a"));
        assertEquals(State.UPDATED, failed.states().get("b"));
        assertEquals("METRICS", failed.problems().get(0).type());

        provider.fail = call -> new IllegalStateException("history.get: stopped at the deadline");
        Instant soon = Instant.now().plusMillis(500);
        MetricHistorySync.Result late = sync.sync(provider, UUID.randomUUID(), UUID.randomUUID(), lease, List.of(mapping("c", cursor)), P1, soon, soon);
        assertEquals(State.DEFERRED, late.states().get("c"));
        assertTrue(late.problems().isEmpty(), "out of time is not an error");
    }

    @Test
    void lockFailuresAndRetriesAreCounted() {
        Instant cursor = M.minus(Duration.ofMinutes(5));
        writer.failFor.put("a", new MetricSliceWriter.SliceFailedException(Failure.LOCK_CONFLICT, "55P03", "busy", null, false, 2, 0));

        MetricHistorySync.Result result = run(mapping("a", cursor));

        assertEquals(2, result.totals().lockRetries);
        assertEquals(1, result.totals().lockFailures);
    }

    /**
     * A slice that failed in the database reports its failure class and SQLSTATE with a ref, never Postgres' text: it holds
     * SQL, tables and constraints, and a device's data detail is shown to customers. Failures of our own keep their sentence.
     */
    @Test
    void aSliceFailedInTheDatabaseIsReportedWithoutItsSql() {
        Instant cursor = M.minus(Duration.ofMinutes(5));
        java.sql.SQLException pg = new java.sql.SQLException("ERROR: canceling statement due to lock timeout\n  Where: SQL statement "
                + "\"SELECT 1 FROM device_metrics WHERE device_id = $1 FOR UPDATE\"", "55P03");
        writer.failFor.put("a", new MetricSliceWriter.SliceFailedException(Failure.LOCK_CONFLICT, "55P03", pg.getMessage(),
                new org.springframework.dao.PessimisticLockingFailureException("lock", pg), false, 2, 0));
        writer.failFor.put("b", new MetricSliceWriter.SliceFailedException(Failure.OWNERSHIP_LOST, null, "gone", null, false, 0, 0));

        MetricHistorySync.Result result = run(mapping("a", cursor), mapping("b", cursor));

        List<String> ofA = result.problems().stream().filter(p -> p.hostId().equals("a")).map(MetricHistorySync.Problem::message).toList();
        List<String> ofB = result.problems().stream().filter(p -> p.hostId().equals("b")).map(MetricHistorySync.Problem::message).toList();
        assertTrue(!ofA.isEmpty() && ofA.stream().allMatch(m -> m.matches("^LOCK_CONFLICT \\(SQLSTATE 55P03\\): database error \\(ref [0-9a-f]{8}\\)$")),
                ofA.toString());
        assertTrue(!ofB.isEmpty() && ofB.stream().allMatch("OWNERSHIP_LOST: gone"::equals), ofB.toString());
    }

    /** A history read that failed on a bug (here a NullPointerException) does not report where in the code it failed. */
    @Test
    void aHistoryReadThatFailedOnABugIsReportedWithoutItsMessage() {
        provider.fail = call -> new NullPointerException("Cannot invoke \"java.util.Map.get(Object)\" because \"item\" is null");

        MetricHistorySync.Result result = run(mapping("c", M.minus(Duration.ofMinutes(5))));

        assertTrue(!result.problems().isEmpty() && result.problems().stream()
                        .allMatch(p -> p.message().matches("^History read failed: unexpected error \\(ref [0-9a-f]{8}\\)$")),
                result.problems().toString());
    }
}
