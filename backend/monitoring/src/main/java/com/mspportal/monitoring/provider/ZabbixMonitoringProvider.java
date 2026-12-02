package com.mspportal.monitoring.provider;

import com.mspportal.integrationcore.dto.DiscoveredResource;
import com.mspportal.integrationcore.dto.MetricHistory;
import com.mspportal.integrationcore.dto.MetricSnapshot;
import com.mspportal.integrationcore.dto.NormalizedAlert;
import com.mspportal.integrationcore.dto.NormalizedMetric;
import com.mspportal.integrationcore.enums.ProviderCapability;
import com.mspportal.integrationcore.exception.MetricHistoryTooLargeException;
import com.mspportal.integrationcore.provider.MonitoringProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Maps Zabbix data to the provider-neutral models. Metric rules follow the item keys of the official
 * Zabbix templates (5.4 to 7.4) for OS agents and SNMP devices. For other templates, CPU, Memory and Disk
 * fall back to percentage items tagged component:cpu/memory/storage whose name says usage; anything else
 * is left out rather than guessed.
 */
@Component
public class ZabbixMonitoringProvider implements MonitoringProvider {

    private static final Logger log = LoggerFactory.getLogger(ZabbixMonitoringProvider.class);
    /** Template items poll every 1 to 3 minutes; an older value is not reported as current. */
    static final Duration STALE_AFTER = Duration.ofMinutes(10);
    static final String STALE = "STALE";
    /** Key prefixes the metric rules read; item.get asks Zabbix for these only. */
    static final String[] METRIC_KEY_PREFIXES = {"system.cpu.util", "vm.memory.util", "vfs.fs.dependent.size", "vfs.fs.size",
            "system.uptime", "system.hw.uptime", "system.net.uptime", "net.if.in", "net.if.out"};
    // Files Docker and Kubernetes mount into a container: agent discovery lists them, but they are not disks
    private static final Set<String> CONTAINER_FILE_MOUNTS = Set.of("/etc/hostname", "/etc/hosts", "/etc/resolv.conf", "/dev/termination-log");
    private static final Pattern FS_USED_PERCENT = Pattern.compile("^vfs\\.fs\\.(?:dependent\\.)?size\\[(.+),pused]$");
    private static final Pattern NET_TRAFFIC = Pattern.compile("^net\\.if\\.(in|out)\\[\"?([^,\"\\]]+)\"?]$");
    private static final String SNMP_ITEM = "20"; // item type
    private static final Set<String> AGENT_ITEMS = Set.of("0", "7"); // Zabbix agent, passive and active
    // preprocessing steps whose effect on a traffic value is known: multiplier, simple change, change per second,
    // range and regex checks, discard unchanged (with or without heartbeat), check for not supported
    private static final Set<String> KNOWN_STEPS = Set.of("1", "9", "10", "13", "14", "15", "19", "20", "26");
    // Like the templates' {$NET.IF.IFNAME.NOT_MATCHES}: loopback and container or virtual links are not host traffic, and
    // bonds and bridges carry what their member NICs already count. shortcut: agent items only give the interface name
    private static final Pattern VIRTUAL_INTERFACE = Pattern.compile(
            "^(lo[0-9.]*|docker.*|veth.*|br.*|virbr.*|bond.*|team.*|cali.*|tunl.*|kube-ipvs.*|Software Loopback Interface.*)$");
    // shortcut: the tag fallback recognises items by name words; a template that names usage differently stays empty
    private static final Pattern USAGE_NAME = Pattern.compile("(?i)utili[sz]ation|usage|\\bused\\b|\\bload\\b");
    // "Available memory in %", "CPU idle time", "Free swap space in %", "Inodes: Free": same tags and unit, other meaning
    private static final Pattern NOT_USAGE_NAME = Pattern.compile("(?i)free|avail|idle|swap|inode");
    private static final Pattern SPACE_NAME = Pattern.compile("(?i)space|storage"); // "Disk utilization" is I/O busy time
    private static final List<String> TAGGED_METRICS = List.of("CPU", "Memory", "Disk");
    private static final int HISTORY_BATCH = 200; // items per history.get (docs/THIET_KE_METRIC_1_PHUT.md §11)
    private static final Set<String> NUMERIC_VALUE_TYPES = Set.of("0", "3"); // float, unsigned
    private static final String[] SEVERITY_NAMES = {"Not classified", "Information", "Warning", "Average", "High", "Disaster"};

    private final ZabbixClient zabbixClient;
    Clock clock = Clock.systemUTC(); // tests pin it to the capture time of the fixtures
    // shortcut: in memory, so a left-out traffic item is logged again after a restart; one entry per such item
    private final Set<String> warnedTraffic = ConcurrentHashMap.newKeySet();
    int historyLimit = 10_000; // rows per history.get; tests lower both
    int sliceRowCap = 50_000;  // rows one write slice may hold in memory

    public ZabbixMonitoringProvider(ZabbixClient zabbixClient) {
        this.zabbixClient = zabbixClient;
    }

    @Override
    public String getProviderName() {
        return "ZABBIX";
    }

    /**
     * Declares the monitoring capabilities that this Zabbix integration actually implements.
     * This list is the authoritative source — the frontend must derive its capability UI from
     * MonitoringProviderRegistry rather than maintaining a hardcoded list.
     */
    @Override
    public Set<ProviderCapability> supportedCapabilities() {
        return Set.of(
                ProviderCapability.MONITORING,
                ProviderCapability.DISCOVER_SITES,
                ProviderCapability.DISCOVER_DEVICES,
                ProviderCapability.DEVICE_METRICS,
                ProviderCapability.DEVICE_ALERTS
        );
    }

    @Override
    public boolean testConnection() {
        return false;
    }

    @Override
    public boolean testConnection(UUID connectionId) {
        try {
            String version = zabbixClient.testConnection(connectionId);
            log.info("Zabbix connection {} OK, version {}", connectionId, version);
            return true;
        } catch (ZabbixApiException e) {
            log.warn("Zabbix connection {} test failed: {}", connectionId, e.getMessage());
            // Our own messages: method, base URL, HTTP code and Zabbix's answer; the credential is never in them
            String label = switch (e.getKind()) {
                case AUTH -> "Sign-in failed";
                case PERMISSION -> "Permission denied";
                case NETWORK -> "Cannot reach Zabbix";
                case SERVER -> "Zabbix server error";
                case RATE_LIMITED -> "Too many requests";
                case INVALID_REQUEST -> "Invalid request";
                case DEADLINE -> "Timed out";
            };
            throw new ZabbixApiException(e.getKind(), label + ": " + e.getMessage(), e);
        } catch (RuntimeException e) {
            log.warn("Zabbix connection {} test failed", connectionId, e);
            // Any other message may hold part of the credential: only its type goes to the screen
            throw new IllegalStateException("Unexpected error (" + e.getClass().getSimpleName() + "), see the server log.");
        }
    }

    @Override
    public List<Object> getSites() {
        return Collections.emptyList();
    }

    @Override
    public List<Object> getDevices() {
        return Collections.emptyList();
    }

    @Override
    public List<Object> getMetrics() {
        return Collections.emptyList();
    }

    @Override
    public List<Object> getAlerts() {
        return Collections.emptyList();
    }

    @Override
    public Object getSummary() {
        return Map.of(
            "provider", "Zabbix",
            "status", "CONNECTED",
            "api", "JSON-RPC (host.get, trigger.get)"
        );
    }

    @Override
    public List<DiscoveredResource> discoverSites() {
        return Collections.emptyList();
    }

    /** Zabbix host groups play the role of sites: they are what a connection's scope is chosen from. */
    @Override
    public List<DiscoveredResource> discoverSites(UUID connectionId) {
        return zabbixClient.getHostGroups(connectionId).stream()
                .map(group -> DiscoveredResource.builder()
                        .externalId(String.valueOf(group.get("groupid")))
                        .name((String) group.get("name"))
                        .type("HOST_GROUP")
                        .rawProperties(Map.of("source", group))
                        .build())
                .toList();
    }

    @Override
    public List<DiscoveredResource> discoverDevices() {
        return Collections.emptyList();
    }

    @Override
    public List<DiscoveredResource> discoverDevices(UUID connectionId) {
        return discoverDevices(connectionId, null);
    }

    @Override
    public List<DiscoveredResource> discoverDevices(UUID connectionId, Instant deadline) {
        try {
            List<DiscoveredResource> resources = new ArrayList<>();
            for (Map<String, Object> host : zabbixClient.getHosts(connectionId, null, deadline)) {
                resources.add(toResource(host));
            }
            return resources;
        } catch (com.mspportal.integrationcore.exception.HostScopeUnreadableException e) {
            throw e; // the sync tells it apart from other failures
        } catch (Exception e) {
            throw new RuntimeException("Zabbix host discovery failed: " + e.getMessage(), e);
        }
    }

    DiscoveredResource toResource(Map<String, Object> host) {
        String name = (String) host.get("name");
        if (name == null || name.isEmpty()) {
            name = (String) host.get("host");
        }
        boolean monitored = !"1".equals(String.valueOf(host.get("status"))); // 1 = disabled in Zabbix
        Map<String, Object> rawProps = new HashMap<>();
        String address = address(interfaces(host));
        if (address != null) {
            rawProps.put("ipAddress", address);
        }
        rawProps.put("status", monitored ? availability(host) : "UNKNOWN");
        rawProps.put("monitored", monitored);
        rawProps.put("source", host); // the host.get object as returned, stored as raw evidence by the sync
        return DiscoveredResource.builder()
                .externalId(String.valueOf(host.get("hostid")))
                .name(name)
                .type(deviceType(host))
                .rawProperties(rawProps)
                .build();
    }

    /**
     * A first guess from how Zabbix reaches the host; import uses it only when it creates the device, so people can
     * correct it. Interface types: 1 agent, 2 SNMP, 3 IPMI (a server's board), 4 JMX (a Java app on a server).
     */
    static String deviceType(Map<String, Object> host) {
        Set<String> types = new HashSet<>();
        interfaces(host).forEach(i -> types.add(String.valueOf(i.get("type"))));
        boolean activeAgent = Set.of("1", "2").contains(String.valueOf(host.get("active_available"))); // agent without an interface
        if (activeAgent || types.contains("1") || types.contains("3") || types.contains("4")) {
            return "SERVER";
        }
        return types.contains("2") ? "NETWORK_DEVICE" : "OTHER";
    }

    /**
     * Availability of every interface plus active agent checks (7.0+): all reachable is ONLINE, none reachable
     * is OFFLINE, a mix is WARNING. Zabbix reports 0 for "not checked yet", which tells nothing.
     */
    static String availability(Map<String, Object> host) {
        Set<String> states = new HashSet<>();
        if (host.get("active_available") != null) {
            states.add(String.valueOf(host.get("active_available")));
        }
        interfaces(host).forEach(i -> states.add(String.valueOf(i.get("available"))));
        states.remove("0");
        states.remove("null");
        if (states.isEmpty()) {
            return "UNKNOWN";
        }
        if (states.equals(Set.of("1"))) {
            return "ONLINE";
        }
        return states.equals(Set.of("2")) ? "OFFLINE" : "WARNING";
    }

    /**
     * The main interface's IP, or its DNS name when the host is reached by name. Zabbix marks one main interface per
     * type, so with several the agent wins, then SNMP, IPMI, JMX: the result must not depend on the order Zabbix lists them.
     */
    private static String address(List<Map<String, Object>> interfaces) {
        Map<String, Object> main = interfaces.stream().filter(i -> "1".equals(String.valueOf(i.get("main"))))
                .min(Comparator.comparing(i -> String.valueOf(i.get("type")))) // 1 agent, 2 SNMP, 3 IPMI, 4 JMX
                .orElse(interfaces.isEmpty() ? null : interfaces.get(0));
        if (main == null) {
            return null;
        }
        String ip = (String) main.get("ip");
        String dns = (String) main.get("dns");
        // HOST-08: the field Zabbix connects through; the other may hold a leftover, such as the form's default 127.0.0.1
        boolean byName = "0".equals(String.valueOf(main.get("useip")));
        String chosen = byName ? dns : ip;
        return chosen != null && !chosen.isEmpty() ? chosen : byName ? ip : dns;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> interfaces(Map<String, Object> host) {
        Object interfaces = host.get("interfaces");
        return interfaces instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }

    @Override
    public List<DiscoveredResource> discoverAlerts() {
        return Collections.emptyList();
    }

    @Override
    public List<DiscoveredResource> discoverAlerts(UUID connectionId) {
        return Collections.emptyList();
    }

    @Override
    public List<NormalizedMetric> getMetrics(UUID connectionId, String externalResourceId) {
        return getMetricsBatch(connectionId, List.of(externalResourceId)).getOrDefault(externalResourceId, List.of());
    }

    /** One item.get for all hosts, limited to the keys the rules use, then per-host normalization. */
    @Override
    public Map<String, List<NormalizedMetric>> getMetricsBatch(UUID connectionId, Collection<String> hostIds) {
        return getMetricsBatch(connectionId, hostIds, null);
    }

    @Override
    public Map<String, List<NormalizedMetric>> getMetricsBatch(UUID connectionId, Collection<String> hostIds, Instant deadline) {
        Map<String, List<Map<String, Object>>> itemsByHost = byHost(zabbixClient.getItems(connectionId, hostIds, deadline, METRIC_KEY_PREFIXES));
        Map<String, List<NormalizedMetric>> result = new HashMap<>();
        itemsByHost.forEach((hostId, items) -> result.put(hostId, normalizeMetrics(items)));

        // One more item.get only when some host misses CPU, Memory or Disk (custom templates, or devices without a disk).
        List<String> incomplete = hostIds.stream().filter(id -> !hasAll(result.get(id))).toList();
        Map<String, List<Map<String, Object>>> taggedByHost =
                byHost(zabbixClient.getComponentPercentItems(connectionId, incomplete, deadline, "cpu", "memory", "storage"));
        Instant oldest = clock.instant().minus(STALE_AFTER);
        taggedByHost.forEach((hostId, items) -> addTagFallback(result.computeIfAbsent(hostId, k -> new ArrayList<>()), items, oldest));
        return result;
    }

    private static Map<String, List<Map<String, Object>>> byHost(List<Map<String, Object>> items) {
        Map<String, List<Map<String, Object>>> byHost = new HashMap<>();
        items.forEach(item -> byHost.computeIfAbsent(String.valueOf(item.get("hostid")), k -> new ArrayList<>()).add(item));
        return byHost;
    }

    /**
     * Per-minute snapshots for [from, to) from history.get, with the items and rules of {@link #getMetricsBatch}
     * (docs/THIET_KE_METRIC_1_PHUT.md §3). Reads from 10 minutes earlier so the STALE rule sees the values before the range.
     */
    @Override
    public MetricHistory getMetricHistory(UUID connectionId, Collection<String> hostIds, Instant from, Instant to, Instant deadline,
                                          LongConsumer rowsRead) {
        Map<String, List<Map<String, Object>>> itemsByHost = byHost(zabbixClient.getItems(connectionId, hostIds, deadline, METRIC_KEY_PREFIXES));
        // Tagged items only for hosts whose keys can never give CPU, Memory and Disk; each minute then fills what is missing
        List<String> incomplete = hostIds.stream()
                .filter(id -> !hasAll(normalize(itemsByHost.getOrDefault(id, List.of()), Instant.EPOCH))).toList();
        Map<String, List<Map<String, Object>>> taggedByHost =
                byHost(zabbixClient.getComponentPercentItems(connectionId, incomplete, deadline, "cpu", "memory", "storage"));

        Map<String, Map<String, Object>> itemsById = new HashMap<>();
        Stream.concat(itemsByHost.values().stream(), taggedByHost.values().stream()).flatMap(List::stream)
                .forEach(item -> itemsById.put(String.valueOf(item.get("itemid")), item));
        Map<String, List<String>> idsByType = new HashMap<>();
        itemsById.forEach((id, item) -> {
            String type = String.valueOf(item.get("value_type"));
            if (NUMERIC_VALUE_TYPES.contains(type)) {
                idsByType.computeIfAbsent(type, k -> new ArrayList<>()).add(id);
            }
        });

        int batches = idsByType.values().stream().mapToInt(ids -> (ids.size() + HISTORY_BATCH - 1) / HISTORY_BATCH).sum();
        HistoryRead read = new HistoryRead(connectionId, deadline, rowsRead, itemsById, batches);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, List<String>> type : idsByType.entrySet()) {
            List<String> ids = type.getValue();
            for (int i = 0; i < ids.size(); i += HISTORY_BATCH) {
                rows.addAll(history(read, ids.subList(i, Math.min(i + HISTORY_BATCH, ids.size())),
                        Integer.parseInt(type.getKey()), from.minus(STALE_AFTER), to));
                if (rows.size() > sliceRowCap) {
                    throw new MetricHistoryTooLargeException("[" + from + ", " + to + "): " + rows.size() + " rows, more than the "
                            + sliceRowCap + " one slice may hold; " + read.details(rows));
                }
            }
        }
        Map<String, List<Map<String, Object>>> rowsByHost = new HashMap<>();
        int skipped = 0;
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = itemsById.get(String.valueOf(row.get("itemid")));
            // HIST-08/09: a row for an item nobody asked for, or without a readable time, is skipped; the others still count
            if (item == null || !isLong(row.get("clock"))) {
                skipped++;
                continue;
            }
            rowsByHost.computeIfAbsent(String.valueOf(item.get("hostid")), k -> new ArrayList<>()).add(row);
        }
        if (skipped > 0) {
            log.warn("history.get of connection {}: {} row(s) skipped (unknown item or unreadable clock)", connectionId, skipped);
        }
        Map<String, List<MetricSnapshot>> snapshots = new HashMap<>();
        rowsByHost.forEach((hostId, hostRows) -> snapshots.put(hostId,
                minuteSnapshots(hostRows, itemsByHost.getOrDefault(hostId, List.of()), taggedByHost.get(hostId), from)));
        return new MetricHistory(snapshots);
    }

    /** One getMetricHistory call: where rows are counted, and what a "too large" report needs (§7). */
    private record HistoryRead(UUID connectionId, Instant deadline, LongConsumer rowsRead,
                               Map<String, Map<String, Object>> itemsById, int batches) {

        /** The item batches read and the five items with the most rows (itemid, key_, rows). */
        String details(List<Map<String, Object>> rows) {
            Map<String, Long> perItem = rows.stream().collect(Collectors.groupingBy(r -> String.valueOf(r.get("itemid")), Collectors.counting()));
            return batches + " item batch(es); most rows: " + perItem.entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed()).limit(5)
                    .map(e -> e.getKey() + " " + itemsById.getOrDefault(e.getKey(), Map.of()).get("key_") + " (" + e.getValue() + ")")
                    .collect(Collectors.joining(", "));
        }
    }

    /** history.get over [from, to); a full page may be cut short, so the range is halved on minute boundaries. */
    private List<Map<String, Object>> history(HistoryRead read, List<String> itemIds, int valueType, Instant from, Instant to) {
        List<Map<String, Object>> rows = zabbixClient.getHistory(read.connectionId(), itemIds, valueType, from, to, historyLimit, read.deadline());
        read.rowsRead().accept(rows.size()); // counted even when this page is split or the call fails later (§8)
        if (rows.size() < historyLimit) {
            return rows;
        }
        long minutes = Duration.between(from, to).toMinutes();
        if (minutes <= 1) {
            throw new MetricHistoryTooLargeException("minute " + from + ": " + rows.size() + " rows or more from " + itemIds.size()
                    + " items in one request (limit " + historyLimit + "); " + read.details(rows));
        }
        Instant middle = from.plus(Duration.ofMinutes(minutes / 2));
        List<Map<String, Object>> both = new ArrayList<>(history(read, itemIds, valueType, from, middle));
        both.addAll(history(read, itemIds, valueType, middle, to));
        return both;
    }

    /** SHA-256 over the sorted "itemid:key_:value_type" of the metric items (§7): changes when the item set does. */
    @Override
    public Map<String, Long> getMetricItemFingerprints(UUID connectionId, Collection<String> hostIds, Instant deadline) {
        Map<String, Long> fingerprints = new HashMap<>();
        byHost(zabbixClient.getItems(connectionId, hostIds, deadline, METRIC_KEY_PREFIXES)).forEach((hostId, items) ->
                fingerprints.put(hostId, sha64(items.stream().map(i -> i.get("itemid") + ":" + i.get("key_") + ":" + i.get("value_type") + ";"))));
        return fingerprints;
    }

    /**
     * Walks one host's history oldest first. The last value of each minute at or after {@code from} is T; each item
     * contributes its last value at or before T unless it is older than T - 10 minutes, and the usual rules run on that.
     */
    List<MetricSnapshot> minuteSnapshots(List<Map<String, Object>> rows, List<Map<String, Object>> items,
                                         List<Map<String, Object>> taggedItems, Instant from) {
        rows.sort(Comparator.comparing(ZabbixMonitoringProvider::sampleTime));
        Map<String, Map<String, Object>> latest = new HashMap<>();
        List<MetricSnapshot> snapshots = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            latest.put(String.valueOf(row.get("itemid")), row);
            Instant t = sampleTime(row);
            Instant minute = t.truncatedTo(ChronoUnit.MINUTES);
            boolean lastOfMinute = i + 1 == rows.size() || !sampleTime(rows.get(i + 1)).truncatedTo(ChronoUnit.MINUTES).equals(minute);
            if (!lastOfMinute || t.isBefore(from)) {
                continue;
            }
            Instant oldest = t.minus(STALE_AFTER);
            // same test as reading(); T only moves forward, so a value dropped here never comes back
            latest.values().removeIf(sample -> Instant.ofEpochSecond(seconds(sample.get("clock"))).isBefore(oldest));
            List<NormalizedMetric> metrics = normalize(atTime(items, latest), oldest);
            if (taggedItems != null) {
                addTagFallback(metrics, atTime(taggedItems, latest), oldest);
            }
            if (!metrics.isEmpty()) {
                snapshots.add(new MetricSnapshot(minute, t, metrics, latest.size(), fingerprint(latest.values()), clockSum(latest.values())));
            }
        }
        return snapshots;
    }

    /** When a history value was measured, at the database's microsecond precision. */
    private static Instant sampleTime(Map<String, Object> row) {
        return Instant.ofEpochSecond(seconds(row.get("clock")), nanos(row.get("ns"))).truncatedTo(ChronoUnit.MICROS);
    }

    private static long seconds(Object value) {
        return Long.parseLong(String.valueOf(value));
    }

    /** ns as Zabbix sends it; a missing or unreadable one counts as 0 (HIST-08). */
    private static long nanos(Object value) {
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static boolean isLong(Object value) {
        try {
            Long.parseLong(String.valueOf(value));
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** The items as item.get would have shown them at T: last value and clock taken from the history. */
    private static List<Map<String, Object>> atTime(List<Map<String, Object>> items, Map<String, Map<String, Object>> latest) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> item : items) {
            Map<String, Object> sample = latest.get(String.valueOf(item.get("itemid")));
            if (sample != null) {
                Map<String, Object> copy = new HashMap<>(item);
                copy.put("lastvalue", sample.get("value"));
                copy.put("lastclock", sample.get("clock"));
                result.add(copy);
            }
        }
        return result;
    }

    /** First 8 bytes of SHA-256 over the sorted "itemid:clock:ns" of the values used. */
    private static long fingerprint(Collection<Map<String, Object>> samples) {
        return sha64(samples.stream().map(s -> s.get("itemid") + ":" + s.get("clock") + ":" + s.get("ns") + ";"));
    }

    /** First 8 bytes of SHA-256 over the lines, sorted so their order never matters. */
    private static long sha64(Stream<String> lines) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            lines.sorted().forEach(line -> sha.update(line.getBytes(StandardCharsets.UTF_8)));
            return ByteBuffer.wrap(sha.digest()).getLong();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long clockSum(Collection<Map<String, Object>> samples) {
        return samples.stream().mapToLong(s -> seconds(s.get("clock")) * 1000 + nanos(s.get("ns")) / 1_000_000).sum();
    }

    private static boolean hasAll(List<NormalizedMetric> metrics) {
        return metrics != null && metrics.stream().filter(m -> !STALE.equals(m.getStatus()))
                .map(NormalizedMetric::getMetricName).toList().containsAll(TAGGED_METRICS);
    }

    /** Fills CPU, Memory and Disk the key rules found no current value for from component-tagged percentage items. */
    void addTagFallback(List<NormalizedMetric> metrics, List<Map<String, Object>> taggedItems, Instant oldest) {
        Set<String> current = new HashSet<>(metrics.stream().filter(m -> !STALE.equals(m.getStatus()))
                .map(NormalizedMetric::getMetricName).toList());
        if (!current.contains("CPU")) {
            replace(metrics, "CPU", "%", combine(tagged(taggedItems, "cpu", false, oldest), false));
        }
        if (!current.contains("Memory")) {
            replace(metrics, "Memory", "%", combine(tagged(taggedItems, "memory", false, oldest), false));
        }
        if (!current.contains("Disk")) {
            replace(metrics, "Disk", "%", tagged(taggedItems, "storage", true, oldest).stream()
                    .max(Comparator.comparingDouble(Reading::value)).orElse(null));
        }
    }

    /** A current value found by the fallback takes the place of a stale one of the same name. */
    private static void replace(List<NormalizedMetric> metrics, String name, String unit, Reading reading) {
        if (reading != null) {
            metrics.removeIf(m -> name.equals(m.getMetricName()));
            add(metrics, name, unit, reading);
        }
    }

    private List<Reading> tagged(List<Map<String, Object>> items, String component, boolean space, Instant oldest) {
        List<Reading> readings = new ArrayList<>();
        for (Map<String, Object> item : items) {
            String name = String.valueOf(item.get("name"));
            // filesystem items the key rules know were already judged there (a container's mounted files are left out on purpose)
            boolean usage = hasComponent(item, component) && USAGE_NAME.matcher(name).find()
                    && !NOT_USAGE_NAME.matcher(name).find() && (!space || SPACE_NAME.matcher(name).find())
                    && !(space && FS_USED_PERCENT.matcher(String.valueOf(item.get("key_"))).matches());
            Reading reading = usage ? reading(item, oldest) : null;
            if (reading != null) {
                readings.add(reading);
            }
        }
        return readings;
    }

    private static boolean hasComponent(Map<String, Object> item, String component) {
        return item.get("tags") instanceof List<?> tags && tags.stream().anyMatch(tag -> tag instanceof Map<?, ?> t
                && "component".equals(t.get("tag")) && component.equals(t.get("value")));
    }

    /**
     * Current values by the rules below, plus, marked STALE, metrics that only have a value older than
     * {@link #STALE_AFTER}: the sync keeps those out of snapshots but can say why a metric is missing.
     */
    List<NormalizedMetric> normalizeMetrics(List<Map<String, Object>> items) {
        List<NormalizedMetric> metrics = normalize(items, clock.instant().minus(STALE_AFTER));
        Set<String> current = new HashSet<>(metrics.stream().map(NormalizedMetric::getMetricName).toList());
        for (NormalizedMetric old : normalize(items, Instant.EPOCH)) {
            if (!current.contains(old.getMetricName())) {
                old.setStatus(STALE);
                metrics.add(old);
            }
        }
        return metrics;
    }

    /** The metric rules, using only values measured at or after {@code oldest}. */
    private List<NormalizedMetric> normalize(List<Map<String, Object>> items, Instant oldest) {
        Map<String, Map<String, Object>> byKey = new HashMap<>();
        items.forEach(item -> byKey.put(String.valueOf(item.get("key_")), item));
        List<NormalizedMetric> metrics = new ArrayList<>();
        // OS agents report one total; SNMP templates report one value per CPU or memory pool, which are averaged.
        add(metrics, "CPU", "%", first(exact(byKey, oldest, "system.cpu.util"), combine(perIndex(items, "system.cpu.util[", oldest), false)));
        add(metrics, "Memory", "%", first(exact(byKey, oldest, "vm.memory.util", "vm.memory.utilization"), combine(perIndex(items, "vm.memory.util[", oldest), false)));
        add(metrics, "Disk", "%", disk(items, oldest));
        add(metrics, "Uptime", "seconds", first(exact(byKey, oldest, "system.uptime"),
                first(perIndex(items, "system.hw.uptime[", oldest).stream().findFirst().orElse(null),
                        perIndex(items, "system.net.uptime[", oldest).stream().findFirst().orElse(null))));
        add(metrics, "NetworkIn", "bps", traffic(items, "in", oldest));
        add(metrics, "NetworkOut", "bps", traffic(items, "out", oldest));
        return metrics;
    }

    /** A value, when it was measured, and the items it was computed from (identity only, so the list stays stable). */
    private record Reading(double value, Instant at, List<Map<String, Object>> items) {
    }

    /** The item's last value, or null when it was never collected or was measured before {@code oldest}. */
    private Reading reading(Map<String, Object> item, Instant oldest) {
        try {
            long lastClock = Long.parseLong(String.valueOf(item.get("lastclock")));
            Instant at = Instant.ofEpochSecond(lastClock);
            if (lastClock == 0 || at.isBefore(oldest)) {
                return null;
            }
            double value = Double.parseDouble(String.valueOf(item.get("lastvalue")));
            // parseDouble also takes "NaN" and "Infinity": no metric is ever that, so such a value counts as missing
            return Double.isFinite(value) ? new Reading(value, at, List.of(itemRef(item))) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Which item a value came from, without the value: stays the same from one poll to the next. */
    private static Map<String, Object> itemRef(Map<String, Object> item) {
        Map<String, Object> ref = new LinkedHashMap<>();
        for (String field : List.of("itemid", "key_", "name", "units")) {
            ref.put(field, item.get(field));
        }
        return ref;
    }

    private Reading exact(Map<String, Map<String, Object>> byKey, Instant oldest, String... keys) {
        for (String key : keys) {
            Map<String, Object> item = byKey.get(key);
            Reading reading = item != null ? reading(item, oldest) : null;
            if (reading != null) {
                return reading;
            }
        }
        return null;
    }

    /** Readings of indexed keys such as system.cpu.util[hrProcessorLoad.1]; agent keys with a mode ("[,idle]") are parts, not totals. */
    private List<Reading> perIndex(List<Map<String, Object>> items, String prefix, Instant oldest) {
        List<Reading> readings = new ArrayList<>();
        for (Map<String, Object> item : items) {
            String key = String.valueOf(item.get("key_"));
            Reading reading = key.startsWith(prefix) && !key.contains(",") ? reading(item, oldest) : null;
            if (reading != null) {
                readings.add(reading);
            }
        }
        return readings;
    }

    /** The system volume when there is one, otherwise the fullest filesystem. */
    private Reading disk(List<Map<String, Object>> items, Instant oldest) {
        Map<String, Reading> byFilesystem = new HashMap<>();
        for (Map<String, Object> item : items) {
            Matcher m = FS_USED_PERCENT.matcher(String.valueOf(item.get("key_")));
            Reading reading = m.matches() ? reading(item, oldest) : null;
            if (reading != null) {
                byFilesystem.put(m.group(1), reading);
            }
        }
        CONTAINER_FILE_MOUNTS.forEach(byFilesystem::remove);
        return first(byFilesystem.get("/"), byFilesystem.get("C:"),
                byFilesystem.values().stream().max(Comparator.comparingDouble(Reading::value)).orElse(null));
    }

    /**
     * Sum of the host's physical interfaces. SNMP interfaces are left out: on a switch or router the same traffic enters
     * one port and leaves another, so a sum counts it twice, and which ports are uplinks is not known yet.
     */
    private Reading traffic(List<Map<String, Object>> items, String direction, Instant oldest) {
        Map<String, Reading> byInterface = new LinkedHashMap<>();
        for (Map<String, Object> item : items) {
            if (SNMP_ITEM.equals(String.valueOf(item.get("type")))) {
                continue;
            }
            Matcher m = NET_TRAFFIC.matcher(String.valueOf(item.get("key_")));
            Reading reading = m.matches() && m.group(1).equals(direction) && !VIRTUAL_INTERFACE.matcher(m.group(2)).matches()
                    ? reading(item, oldest) : null;
            Double factor = reading != null ? bitsFactor(item) : null;
            if (factor != null) {
                // net.if.in[eth0] and net.if.in["eth0"] measure the same interface: it counts once
                byInterface.merge(m.group(2), new Reading(reading.value() * factor, reading.at(), reading.items()),
                        (a, b) -> a.value() >= b.value() ? a : b);
            }
        }
        return combine(new ArrayList<>(byInterface.values()), true);
    }

    /**
     * What turns a traffic value into bits per second, or null when it is no rate. An agent item returns a byte
     * counter, so its preprocessing says what it became; other items, or a step not known here, are read by their unit.
     */
    private Double bitsFactor(Map<String, Object> item) {
        if (AGENT_ITEMS.contains(String.valueOf(item.get("type"))) && item.get("preprocessing") instanceof List<?> steps) {
            List<String> types = steps.stream().map(step -> step instanceof Map<?, ?> map ? String.valueOf(map.get("type")) : "?").toList();
            Double multiplier = multiplier(steps);
            if (KNOWN_STEPS.containsAll(types) && multiplier != null) {
                if (types.contains("9")) {
                    return leftOut(item, "change per interval, not per second");
                }
                if (!types.contains("10")) {
                    return leftOut(item, "no change per second, the value is a byte counter");
                }
                return multiplier != 0 ? 8 / multiplier : leftOut(item, "multiplied by 0");
            }
        }
        return switch (String.valueOf(item.get("units"))) {
            case "bps", "b/s" -> 1.0;
            case "Bps", "B/s" -> 8.0;
            default -> leftOut(item, "unit '" + item.get("units") + "' is neither bits nor bytes per second");
        };
    }

    /** Product of the custom multipliers, or null when one is not a plain number (a macro, for example). */
    private static Double multiplier(List<?> steps) {
        double product = 1;
        for (Object step : steps) {
            if (step instanceof Map<?, ?> map && "1".equals(String.valueOf(map.get("type")))) {
                try {
                    product *= Double.parseDouble(String.valueOf(map.get("params")).trim());
                } catch (NumberFormatException e) {
                    return null;
                }
            }
        }
        return Double.isFinite(product) ? product : null;
    }

    private Double leftOut(Map<String, Object> item, String reason) {
        if (warnedTraffic.add(item.get("hostid") + ":" + item.get("itemid"))) {
            log.warn("Traffic item {} {} of host {} left out: {}", item.get("itemid"), item.get("key_"), item.get("hostid"), reason);
        }
        return null;
    }

    private static Reading combine(List<Reading> readings, boolean sum) {
        if (readings.isEmpty()) {
            return null;
        }
        double total = readings.stream().mapToDouble(Reading::value).sum();
        Instant latest = readings.stream().map(Reading::at).max(Comparator.naturalOrder()).orElseThrow();
        List<Map<String, Object>> items = readings.stream().flatMap(r -> r.items().stream()).toList();
        return new Reading(sum ? total : total / readings.size(), latest, items);
    }

    private static Reading first(Reading... candidates) {
        for (Reading candidate : candidates) {
            if (candidate != null) {
                return candidate;
            }
        }
        return null;
    }

    private static void add(List<NormalizedMetric> metrics, String name, String unit, Reading reading) {
        if (reading != null) {
            metrics.add(NormalizedMetric.builder().metricName(name).value(reading.value()).unit(unit)
                    .timestamp(reading.at()).source("ZABBIX").raw(reading.items()).build());
        }
    }

    @Override
    public List<NormalizedAlert> getAlerts(UUID connectionId, String externalResourceId) {
        return getAlertsBatch(connectionId, List.of(externalResourceId)).getOrDefault(externalResourceId, List.of());
    }

    /** One problem.get for all hosts; a problem whose trigger spans several hosts is listed under each of them. */
    @Override
    public Map<String, List<NormalizedAlert>> getAlertsBatch(UUID connectionId, Collection<String> hostIds) {
        return getAlertsBatch(connectionId, hostIds, null);
    }

    @Override
    public Map<String, List<NormalizedAlert>> getAlertsBatch(UUID connectionId, Collection<String> hostIds, Instant deadline) {
        Map<String, List<NormalizedAlert>> result = new HashMap<>();
        for (Map<String, Object> problem : zabbixClient.getProblems(connectionId, hostIds, deadline)) {
            NormalizedAlert alert = toAlert(problem);
            for (Object hostId : (List<?>) problem.getOrDefault("hostids", List.of())) {
                if (hostIds.contains(String.valueOf(hostId))) {
                    result.computeIfAbsent(String.valueOf(hostId), k -> new ArrayList<>()).add(alert);
                }
            }
        }
        return result;
    }

    /** Zabbix severities 0-5 fold into INFO/WARNING/CRITICAL; the original level and name are kept alongside. */
    static NormalizedAlert toAlert(Map<String, Object> problem) {
        String eventId = String.valueOf(problem.get("eventid"));
        int severity;
        try {
            severity = Math.max(0, Math.min(5, Integer.parseInt(String.valueOf(problem.get("severity")))));
        } catch (NumberFormatException e) {
            severity = 0;
        }
        Instant recoveredAt = epoch(problem.get("r_clock"));
        Object recoveryEvent = problem.get("r_eventid");
        // PROB-06: recovered only on evidence (a recovery time or event); a missing field is no evidence
        boolean recovered = recoveredAt != null || (recoveryEvent != null && !"0".equals(String.valueOf(recoveryEvent)));
        return NormalizedAlert.builder()
                .externalId(eventId)
                .title((String) problem.get("name"))
                .description("Zabbix event " + eventId + ", severity " + SEVERITY_NAMES[severity] + " (" + severity + ")")
                .severity(severity >= 4 ? "CRITICAL" : severity >= 2 ? "WARNING" : "INFO")
                .providerSeverity(String.valueOf(severity))
                .providerSeverityLabel(SEVERITY_NAMES[severity])
                .status(recovered ? "RESOLVED" : "OPEN")
                .occurredAt(epoch(problem.get("clock")))
                .recoveredAt(recoveredAt)
                .acknowledged("1".equals(String.valueOf(problem.get("acknowledged"))))
                .suppressed("1".equals(String.valueOf(problem.get("suppressed")))) // maintenance, or by hand (6.2+)
                .raw(problem)
                .source("ZABBIX")
                .build();
    }

    private static Instant epoch(Object seconds) {
        try {
            long value = Long.parseLong(String.valueOf(seconds));
            return value == 0 ? null : Instant.ofEpochSecond(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
