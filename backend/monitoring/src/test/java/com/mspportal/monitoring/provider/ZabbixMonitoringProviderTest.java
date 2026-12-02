package com.mspportal.monitoring.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.integrationcore.dto.DiscoveredResource;
import com.mspportal.integrationcore.dto.MetricHistory;
import com.mspportal.integrationcore.dto.MetricSnapshot;
import com.mspportal.integrationcore.dto.NormalizedAlert;
import com.mspportal.integrationcore.dto.NormalizedMetric;
import com.mspportal.integrationcore.exception.MetricHistoryTooLargeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Mapping rules, checked on payloads captured from the lab (Linux agents) and on template-shaped Windows and SNMP items. */
class ZabbixMonitoringProviderTest {

    private final ZabbixMonitoringProvider provider = new ZabbixMonitoringProvider(mock(ZabbixClient.class));

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> fixture(String version, String name) throws IOException {
        try (InputStream in = ZabbixMonitoringProviderTest.class.getResourceAsStream("/zabbix/" + version + "/" + name)) {
            return (List<Map<String, Object>>) new ObjectMapper().readValue(in, Map.class).get("result");
        }
    }

    private void now(long epochSeconds) {
        provider.clock = Clock.fixed(Instant.ofEpochSecond(epochSeconds), ZoneOffset.UTC);
    }

    private Instant oldest() {
        return provider.clock.instant().minus(ZabbixMonitoringProvider.STALE_AFTER);
    }

    private static Map<String, Object> item(String key, String value, long clock) {
        return Map.of("key_", key, "lastvalue", value, "lastclock", String.valueOf(clock), "hostid", "1");
    }

    /** A traffic item without type or preprocessing (as the lab fixtures): read by its unit. */
    private static Map<String, Object> bpsItem(String key, String value, long clock) {
        Map<String, Object> item = new HashMap<>(item(key, value, clock));
        item.put("units", "bps");
        return item;
    }

    /** A traffic item as item.get returns it with selectPreprocessing; a step is "type" or "type:params". */
    private static Map<String, Object> trafficItem(String itemId, String key, String value, String type, String units, String... steps) {
        Map<String, Object> item = new HashMap<>(item(key, value, 990));
        item.putAll(Map.of("itemid", itemId, "type", type, "units", units, "value_type", "3", "preprocessing", Arrays.stream(steps)
                .map(step -> Map.of("type", step.split(":")[0], "params", step.contains(":") ? step.split(":", 2)[1] : "")).toList()));
        return item;
    }

    private static Map<String, Double> values(List<NormalizedMetric> metrics) {
        return metrics.stream().collect(Collectors.toMap(NormalizedMetric::getMetricName, NormalizedMetric::getValue));
    }

    @ParameterizedTest
    @ValueSource(strings = {"7.0", "7.4"})
    void labHostsGetTheirStatusFromInterfaces(String version) throws IOException {
        Map<String, DiscoveredResource> byName = new HashMap<>();
        for (Map<String, Object> host : fixture(version, "host.get.json")) {
            DiscoveredResource resource = provider.toResource(host);
            byName.put(resource.getName(), resource);
        }

        assertEquals("ONLINE", byName.get("lab-agent-1").getRawProperties().get("status"));
        assertEquals("ONLINE", byName.get("lab-agent-2").getRawProperties().get("status"));
        assertEquals("OFFLINE", byName.get("lab-offline-host").getRawProperties().get("status"));
        assertEquals(true, byName.get("lab-agent-1").getRawProperties().get("monitored"));
        // the lab reaches agents by DNS name, so the address falls back to it
        assertEquals("lab-agent-1", byName.get("lab-agent-1").getRawProperties().get("ipAddress"));
        assertEquals("SERVER", byName.get("lab-offline-host").getType(), "an agent host is a server even when down");
    }

    @Test
    void deviceTypeFollowsHowZabbixReachesTheHost() {
        Map<String, Object> agent = Map.of("type", "1");
        Map<String, Object> snmp = Map.of("type", "2");
        Map<String, Object> ipmi = Map.of("type", "3");
        Map<String, Object> jmx = Map.of("type", "4");

        assertEquals("SERVER", ZabbixMonitoringProvider.deviceType(Map.of("interfaces", List.of(agent))));
        assertEquals("SERVER", ZabbixMonitoringProvider.deviceType(Map.of("interfaces", List.of(snmp, agent))), "agent wins over SNMP");
        assertEquals("NETWORK_DEVICE", ZabbixMonitoringProvider.deviceType(Map.of("interfaces", List.of(snmp))));
        assertEquals("SERVER", ZabbixMonitoringProvider.deviceType(Map.of("interfaces", List.of(ipmi))));
        assertEquals("SERVER", ZabbixMonitoringProvider.deviceType(Map.of("interfaces", List.of(jmx))));
        assertEquals("SERVER", ZabbixMonitoringProvider.deviceType(Map.of("interfaces", List.of(), "active_available", "1")), "active agent, no interface");
        assertEquals("OTHER", ZabbixMonitoringProvider.deviceType(Map.of("interfaces", List.of(), "active_available", "0")));
    }

    @Test
    void addressPrefersTheAgentInterfaceWhateverTheOrder() {
        Map<String, Object> snmp = Map.of("type", "2", "main", "1", "ip", "10.99.1.2");
        Map<String, Object> agent = Map.of("type", "1", "main", "1", "ip", "10.99.0.2");

        for (List<Map<String, Object>> interfaces : List.of(List.of(snmp, agent), List.of(agent, snmp))) {
            Map<String, Object> host = Map.of("hostid", "9", "host", "both", "status", "0", "interfaces", interfaces);
            assertEquals("10.99.0.2", provider.toResource(host).getRawProperties().get("ipAddress"));
        }
    }

    @Test
    void diskSkipsFilesAContainerHasMountedIn() {
        now(1_000);
        Map<String, Double> values = values(provider.normalizeMetrics(List.of(
                item("vfs.fs.dependent.size[/etc/hostname,pused]", "90", 990),
                item("vfs.fs.dependent.size[/etc/resolv.conf,pused]", "95", 990),
                item("vfs.fs.dependent.size[/data,pused]", "40", 990))));
        assertEquals(40.0, values.get("Disk"), "the fullest real filesystem");

        assertNull(values(provider.normalizeMetrics(List.of(item("vfs.fs.dependent.size[/etc/hosts,pused]", "90", 990)))).get("Disk"),
                "nothing left after the files: no disk rather than a made-up one");

        // the Linux template tags these items component:storage: the tag fallback must not bring them back
        List<NormalizedMetric> metrics = new ArrayList<>(provider.normalizeMetrics(List.of(item("vfs.fs.dependent.size[/etc/hosts,pused]", "90", 990))));
        provider.addTagFallback(metrics, List.of(tagged("1", "vfs.fs.dependent.size[/etc/hosts,pused]", "FS [/etc/hosts]: Space: Used, in %", "90", "storage")), oldest());
        assertNull(values(metrics).get("Disk"));
    }

    @Test
    void disabledHostIsNotMonitoredRatherThanOffline() {
        Map<String, Object> host = Map.of("hostid", "9", "host", "old-server", "status", "1",
                "interfaces", List.of(Map.of("main", "1", "ip", "10.0.0.9", "available", "2")));

        Map<String, Object> props = provider.toResource(host).getRawProperties();

        assertEquals(false, props.get("monitored"));
        assertEquals("UNKNOWN", props.get("status"));
        assertEquals("10.0.0.9", props.get("ipAddress"));
    }

    @Test
    void availabilityCombinesInterfacesAndActiveChecks() {
        Map<String, Object> agentUp = Map.of("available", "1");
        Map<String, Object> snmpDown = Map.of("available", "2");
        Map<String, Object> notCheckedYet = Map.of("available", "0");

        assertEquals("WARNING", ZabbixMonitoringProvider.availability(Map.of("interfaces", List.of(agentUp, snmpDown))));
        assertEquals("UNKNOWN", ZabbixMonitoringProvider.availability(Map.of("interfaces", List.of(notCheckedYet), "active_available", "0")));
        assertEquals("OFFLINE", ZabbixMonitoringProvider.availability(Map.of("interfaces", List.of(), "active_available", "2")));
        assertEquals("ONLINE", ZabbixMonitoringProvider.availability(Map.of("interfaces", List.of(agentUp), "active_available", "1")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"7.0", "7.4"})
    void linuxAgentItemsFromTheLab(String version) throws IOException {
        String agentId = fixture(version, "host.get.json").stream()
                .filter(h -> "lab-agent-1".equals(h.get("host"))).findFirst().orElseThrow().get("hostid").toString();
        List<Map<String, Object>> all = fixture(version, "item.get.json");
        List<Map<String, Object>> items = all.stream().filter(i -> agentId.equals(i.get("hostid"))).toList();
        Map<String, Map<String, Object>> byKey = items.stream().collect(Collectors.toMap(i -> (String) i.get("key_"), i -> i));
        now(all.stream().mapToLong(i -> Long.parseLong((String) i.get("lastclock"))).max().orElseThrow() + 60);

        List<NormalizedMetric> metrics = provider.normalizeMetrics(items);
        Map<String, Double> values = values(metrics);

        // the totals, not the neighbours that a keyword search used to pick ("CPU idle time", "Available memory in %")
        assertEquals(Double.parseDouble((String) byKey.get("system.cpu.util").get("lastvalue")), values.get("CPU"));
        assertEquals(Double.parseDouble((String) byKey.get("vm.memory.util").get("lastvalue")), values.get("Memory"));
        assertEquals(Double.parseDouble((String) byKey.get("system.uptime").get("lastvalue")), values.get("Uptime"));
        assertEquals(Double.parseDouble((String) byKey.get("net.if.in[\"eth0\"]").get("lastvalue")), values.get("NetworkIn"));
        assertEquals(Double.parseDouble((String) byKey.get("net.if.out[\"eth0\"]").get("lastvalue")), values.get("NetworkOut"));
        // the lab containers only list the files Docker mounts in (/etc/hostname...): those are no disk
        assertTrue(items.stream().anyMatch(i -> ((String) i.get("key_")).contains("[/etc/hostname,pused]")));
        assertNull(values.get("Disk"));
        NormalizedMetric cpu = metrics.stream().filter(m -> "CPU".equals(m.getMetricName())).findFirst().orElseThrow();
        assertEquals(Instant.ofEpochSecond(Long.parseLong((String) byKey.get("system.cpu.util").get("lastclock"))), cpu.getTimestamp());
    }

    @ParameterizedTest
    @ValueSource(strings = {"7.0", "7.4"})
    void unreachableHostReportsNoValues(String version) throws IOException {
        String offlineId = fixture(version, "host.get.json").stream()
                .filter(h -> "lab-offline-host".equals(h.get("host"))).findFirst().orElseThrow().get("hostid").toString();
        List<Map<String, Object>> items = fixture(version, "item.get.json").stream().filter(i -> offlineId.equals(i.get("hostid"))).toList();
        now(Instant.now().getEpochSecond());

        assertFalse(items.isEmpty());
        assertTrue(provider.normalizeMetrics(items).isEmpty(), "items that were never collected are not zeros");
    }

    @Test
    void valuesOlderThanTheStaleWindowAreMarkedStaleNotCurrent() {
        now(10_000);
        long oldClock = 10_000 - ZabbixMonitoringProvider.STALE_AFTER.getSeconds() - 1;
        List<Map<String, Object>> items = List.of(
                item("system.cpu.util", "50", oldClock),
                item("vm.memory.util", "40", 9_990));

        List<NormalizedMetric> metrics = provider.normalizeMetrics(items);

        NormalizedMetric memory = metrics.stream().filter(m -> "Memory".equals(m.getMetricName())).findFirst().orElseThrow();
        NormalizedMetric cpu = metrics.stream().filter(m -> "CPU".equals(m.getMetricName())).findFirst().orElseThrow();
        assertNull(memory.getStatus(), "a current value carries no status");
        assertEquals(ZabbixMonitoringProvider.STALE, cpu.getStatus(), "the old value is reported, but as stale");
        assertEquals(Instant.ofEpochSecond(oldClock), cpu.getTimestamp());
        assertEquals(2, metrics.size());
    }

    @Test
    void notANumberInfinityAndGarbageAreNoValues() {
        now(1_000);
        Map<String, Double> values = values(provider.normalizeMetrics(List.of(
                item("system.cpu.util", "NaN", 990),
                item("vm.memory.util", "Infinity", 990),
                item("system.uptime", "-Infinity", 990),
                item("vfs.fs.dependent.size[/,pused]", "n/a", 990),
                bpsItem("net.if.in[\"eth0\"]", "100", 990))));

        assertEquals(Map.of("NetworkIn", 100.0), values, "parseDouble takes NaN and Infinity; they must still count as missing");
    }

    @Test
    void aCurrentValueFromTheTagFallbackReplacesAStaleOne() {
        now(10_000);
        List<NormalizedMetric> metrics = new ArrayList<>(provider.normalizeMetrics(List.of(
                item("vm.memory.util", "40", 10_000 - ZabbixMonitoringProvider.STALE_AFTER.getSeconds() - 1))));

        provider.addTagFallback(metrics, List.of(Map.of("key_", "vendor.mem", "name", "Memory usage", "lastvalue", "55",
                "lastclock", "9990", "hostid", "1", "tags", List.of(Map.of("tag", "component", "value", "memory")))), oldest());

        assertEquals(1, metrics.size());
        assertEquals(55.0, metrics.get(0).getValue());
        assertNull(metrics.get(0).getStatus());
    }

    @Test
    void windowsAgentItems() {
        now(1_000);
        List<Map<String, Object>> items = List.of(
                item("system.cpu.util", "20", 990),
                item("vm.memory.util", "40", 990),
                item("vfs.fs.dependent.size[C:,pused]", "55", 990),
                item("vfs.fs.dependent.size[D:,pused]", "90", 990),
                item("system.uptime", "1000", 990),
                bpsItem("net.if.in[\"{6A1F2C3D-0000-1111-2222-333344445555}\"]", "100", 990),
                bpsItem("net.if.in[\"{7B2E3D4C-0000-1111-2222-333344445555}\"]", "50", 990),
                item("net.if.in[\"{6A1F2C3D-0000-1111-2222-333344445555}\",dropped]", "5", 990));

        Map<String, Double> values = values(provider.normalizeMetrics(items));

        assertEquals(20.0, values.get("CPU"));
        assertEquals(40.0, values.get("Memory"));
        assertEquals(55.0, values.get("Disk"), "the system volume wins over a fuller data volume");
        assertEquals(1000.0, values.get("Uptime"));
        assertEquals(150.0, values.get("NetworkIn"));
    }

    private static Map<String, Object> snmpItem(String key, String value, long clock) {
        Map<String, Object> item = new HashMap<>(item(key, value, clock));
        item.put("type", "20");
        return item;
    }

    @Test
    void snmpDeviceItemsAreAveragedAndItsPortsAreNotSummed() {
        now(1_000);
        List<Map<String, Object>> items = List.of(
                snmpItem("system.cpu.util[hrProcessorLoad.1]", "10", 990),
                snmpItem("system.cpu.util[hrProcessorLoad.2]", "30", 990),
                snmpItem("vm.memory.util[vm.memory.util.1]", "50", 990),
                snmpItem("system.hw.uptime[hrSystemUptime.0]", "99", 990),
                snmpItem("net.if.in[ifHCInOctets.1]", "1000", 990),
                snmpItem("net.if.in[ifHCInOctets.2]", "500", 990));

        Map<String, Double> values = values(provider.normalizeMetrics(items));

        assertEquals(20.0, values.get("CPU"));
        assertEquals(50.0, values.get("Memory"));
        assertEquals(99.0, values.get("Uptime"));
        assertNull(values.get("NetworkIn"), "traffic in at one port leaves at another: a sum would count it twice");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> sourceItems(List<NormalizedMetric> metrics, String name) {
        return (List<Map<String, Object>>) metrics.stream().filter(m -> m.getMetricName().equals(name)).findFirst().orElseThrow().getRaw();
    }

    @Test
    void metricsNameTheItemsTheyCameFromButNotTheirValues() {
        now(1_000);
        List<NormalizedMetric> metrics = provider.normalizeMetrics(List.of(
                item("system.cpu.util[hrProcessorLoad.1]", "10", 990),
                item("system.cpu.util[hrProcessorLoad.2]", "30", 990),
                item("vm.memory.util", "40", 990)));

        assertEquals(List.of("system.cpu.util[hrProcessorLoad.1]", "system.cpu.util[hrProcessorLoad.2]"),
                sourceItems(metrics, "CPU").stream().map(i -> i.get("key_")).toList(), "an average lists every item in it");
        assertEquals("vm.memory.util", sourceItems(metrics, "Memory").get(0).get("key_"));
        assertTrue(metrics.stream().flatMap(m -> ((List<Map<String, Object>>) m.getRaw()).stream())
                .noneMatch(i -> i.containsKey("lastvalue") || i.containsKey("lastclock")), "values change every poll, so they stay out");

        List<NormalizedMetric> fallback = new ArrayList<>();
        provider.addTagFallback(fallback, List.of(tagged("1", "vendor.mem", "Memory usage", "60", "memory")), oldest());
        assertEquals("vendor.mem", sourceItems(fallback, "Memory").get(0).get("key_"));
    }

    @Test
    void virtualInterfacesAndLookalikeItemsAreIgnored() {
        now(1_000);
        List<Map<String, Object>> items = List.of(
                bpsItem("net.if.in[\"eth0\"]", "100", 990),
                bpsItem("net.if.in[\"lo\"]", "999", 990),
                bpsItem("net.if.in[\"docker0\"]", "999", 990),
                bpsItem("net.if.in[\"veth12ab\"]", "999", 990),
                bpsItem("net.if.in[\"bond0\"]", "999", 990),
                bpsItem("net.if.in[\"br0\"]", "999", 990),
                bpsItem("net.if.in[\"team0\"]", "999", 990),
                item("system.cpu.util[,idle]", "95", 990),
                item("system.cpu.load[all,avg1]", "3", 990),
                item("vm.memory.size[pavailable]", "76", 990));

        Map<String, Double> values = values(provider.normalizeMetrics(items));

        assertEquals(Map.of("NetworkIn", 100.0), values, "no CPU or memory is guessed from look-alike items");
    }

    @Test
    void trafficIsReadTheWayZabbixPreprocessesIt() {
        now(1_000);
        List<NormalizedMetric> metrics = provider.normalizeMetrics(List.of(
                trafficItem("1", "net.if.in[\"eth0\"]", "1000", "0", "bps", "10", "1:8"), // the template: bits per second
                trafficItem("2", "net.if.in[\"eth1\"]", "100", "7", "", "10"), // bytes per second, unit left empty
                trafficItem("3", "net.if.in[\"eth2\"]", "5000000", "0", "bps", "1:8"), // a byte counter, whatever the unit says
                trafficItem("4", "net.if.in[\"eth3\"]", "999", "0", "bps", "9", "1:8"), // change per interval, not per second
                trafficItem("5", "net.if.in[\"eth4\"]", "10", "0", "Bps", "21:return value;"), // a script: the unit decides
                trafficItem("6", "net.if.in[\"eth5\"]", "7", "0", "bps", "10", "1:{$NET.MULT}"))); // a macro: the unit decides

        assertEquals(Map.of("NetworkIn", 1000 + 800 + 80 + 7.0), values(metrics));
        assertEquals(List.of("1", "2", "5", "6"), sourceItems(metrics, "NetworkIn").stream().map(i -> i.get("itemid")).sorted().toList());
    }

    @Test
    void trafficOfOtherItemTypesIsReadByItsUnit() {
        now(1_000);
        Map<String, Double> values = values(provider.normalizeMetrics(List.of(
                trafficItem("1", "net.if.in[\"eth0\"]", "100", "18", "bps"), // dependent: the master did the work
                trafficItem("2", "net.if.in[\"eth1\"]", "50", "2", "", "10")))); // trapper without a unit: unknown

        assertEquals(Map.of("NetworkIn", 100.0), values);
    }

    @Test
    void anInterfaceCountsOnceWhateverItsItems() {
        now(1_000);
        Map<String, Double> values = values(provider.normalizeMetrics(List.of(
                trafficItem("1", "net.if.in[eth0]", "300", "0", "bps", "10", "1:8"),
                trafficItem("2", "net.if.in[\"eth0\"]", "200", "7", "bps", "10", "1:8"),
                trafficItem("3", "net.if.in[\"eth1\"]", "100", "0", "bps", "10", "1:8"))));

        assertEquals(Map.of("NetworkIn", 400.0), values, "the larger of the two eth0 items, plus eth1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"7.0", "7.4"})
    void labProblemsKeepTheirZabbixSeverity(String version) throws IOException {
        for (Map<String, Object> problem : fixture(version, "problem.get.json")) {
            NormalizedAlert alert = ZabbixMonitoringProvider.toAlert(problem);
            String expected = switch ((String) problem.get("severity")) {
                case "4", "5" -> "CRITICAL";
                case "2", "3" -> "WARNING";
                default -> "INFO";
            };
            assertEquals(expected, alert.getSeverity(), alert.getTitle());
            assertTrue(alert.getDescription().contains("(" + problem.get("severity") + ")"));
            assertEquals(problem.get("severity"), alert.getProviderSeverity(), "the provider's own level is kept");
            assertTrue(List.of("Not classified", "Information", "Warning", "Average", "High", "Disaster")
                    .contains(alert.getProviderSeverityLabel()));
            assertEquals("OPEN", alert.getStatus());
            assertFalse(alert.isAcknowledged());
            assertSame(problem, alert.getRaw());
        }
    }

    @Test
    void acknowledgedAndRecoveredProblem() {
        NormalizedAlert alert = ZabbixMonitoringProvider.toAlert(Map.of(
                "eventid", "501", "name", "Disk full", "severity", "3", "acknowledged", "1",
                "clock", "1700000000", "r_eventid", "502", "r_clock", "1700000600"));

        assertEquals("RESOLVED", alert.getStatus());
        assertEquals(Instant.ofEpochSecond(1700000600), alert.getRecoveredAt());
        assertTrue(alert.isAcknowledged());
        assertTrue(alert.getDescription().contains("Average (3)"));
        assertEquals("WARNING", alert.getSeverity());
        assertEquals("3", alert.getProviderSeverity());
        assertEquals("Average", alert.getProviderSeverityLabel());

        NormalizedAlert broken = ZabbixMonitoringProvider.toAlert(Map.of("eventid", "1", "severity", "x", "clock", "0", "r_eventid", "0"));
        assertNull(broken.getOccurredAt());
        assertEquals("0", broken.getProviderSeverity(), "an unreadable level falls back to Not classified");
        assertEquals("Not classified", broken.getProviderSeverityLabel());
    }

    private static Map<String, Object> tagged(String hostId, String key, String name, String value, String... components) {
        return Map.of("key_", key, "name", name, "lastvalue", value, "lastclock", "990", "hostid", hostId,
                "tags", Arrays.stream(components).map(c -> Map.of("tag", "component", "value", c)).toList());
    }

    @Test
    void customTemplateGetsCpuMemoryAndDiskFromComponentTags() {
        now(1_000);
        List<NormalizedMetric> metrics = new ArrayList<>();

        provider.addTagFallback(metrics, List.of(
                tagged("1", "vendor.cpu.busy[0]", "Core 0: CPU utilization", "10", "cpu"),
                tagged("1", "vendor.cpu.busy[1]", "Core 1: CPU utilization", "30", "cpu"),
                tagged("1", "vendor.mem", "Memory usage", "60", "memory"),
                tagged("1", "vendor.vol[/data]", "Volume /data: Space used", "70", "storage"),
                tagged("1", "vendor.vol[/]", "Volume /: Space used", "40", "storage")), oldest());

        assertEquals(Map.of("CPU", 20.0, "Memory", 60.0, "Disk", 70.0), values(metrics));
    }

    @Test
    void tagFallbackSkipsLookalikesAndKeepsWhatTheKeyRulesFound() {
        now(1_000);
        // tagged items of the official Linux template (seen in the 7.0 lab) that are in percent but are not usage
        List<Map<String, Object>> lookalikes = List.of(
                tagged("1", "system.cpu.util[,idle]", "CPU idle time", "95", "cpu"),
                tagged("1", "system.cpu.util[,user]", "CPU user time", "3", "cpu"),
                tagged("1", "vm.memory.size[pavailable]", "Available memory in %", "76", "memory"),
                tagged("1", "system.swap.size[,pfree]", "Free swap space in %", "100", "memory", "storage"),
                tagged("1", "vfs.fs.dependent.inode[/,pfree]", "FS [/]: Inodes: Free, in %", "90", "storage"),
                tagged("1", "vfs.dev.util[sda]", "sda: Disk utilization", "80", "storage"),
                tagged("1", "vendor.cpu", "CPU utilization", "77", "cpu"));
        List<NormalizedMetric> metrics = new ArrayList<>(provider.normalizeMetrics(List.of(item("system.cpu.util", "12", 990))));

        provider.addTagFallback(metrics, lookalikes, oldest());

        assertEquals(Map.of("CPU", 12.0), values(metrics), "key rules win; idle, available, free, inode and I/O items are not usage");
    }

    @Test
    void tagLookupAsksOnlyForHostsMissingAMetric() {
        ZabbixClient client = mock(ZabbixClient.class);
        ZabbixMonitoringProvider batchProvider = new ZabbixMonitoringProvider(client);
        batchProvider.clock = Clock.fixed(Instant.ofEpochSecond(1_000), ZoneOffset.UTC);
        Map<String, Object> cpu2 = new HashMap<>(item("system.cpu.util", "5", 990));
        cpu2.put("hostid", "2");
        when(client.getItems(any(), any(), any(), any(String[].class))).thenReturn(List.of( // deadline null: no deadline
                item("system.cpu.util", "20", 990), item("vm.memory.util", "40", 990),
                item("vfs.fs.dependent.size[/,pused]", "55", 990), cpu2));
        when(client.getComponentPercentItems(any(), any(), any(), any(String[].class))).thenReturn(List.of(
                tagged("2", "vendor.mem", "Memory usage", "60", "memory")));

        Map<String, List<NormalizedMetric>> result = batchProvider.getMetricsBatch(UUID.randomUUID(), List.of("1", "2"));

        verify(client).getComponentPercentItems(any(), eq(List.of("2")), (Instant) isNull(), eq("cpu"), eq("memory"), eq("storage"));
        assertEquals(Map.of("CPU", 5.0, "Memory", 60.0), values(result.get("2")));
        assertEquals(3, result.get("1").size());
    }

    private static final Instant TEN = Instant.parse("2026-10-16T10:00:00Z");

    private static Instant at(String time) {
        return Instant.parse("2026-10-16T" + time + "Z");
    }

    /** A history.get row as Zabbix returns it: every field a string. */
    private static Map<String, Object> row(String itemId, String time, long ns, String value) {
        return Map.of("itemid", itemId, "clock", String.valueOf(at(time).getEpochSecond()), "ns", String.valueOf(ns), "value", value);
    }

    private static Map<String, Object> historyItem(String itemId, String hostId, String key, String valueType) {
        return Map.of("itemid", itemId, "hostid", hostId, "key_", key, "name", key, "units", "%", "value_type", valueType,
                "lastvalue", "0", "lastclock", "1"); // item.get also returns the current value, which history replaces
    }

    @Test
    void minuteSnapshotsFollowTheDesignExample() {
        // CPU at 10:01:10, 10:01:40, 10:03:20 and RAM last measured at 09:50 (docs/THIET_KE_METRIC_1_PHUT.md §3)
        List<Map<String, Object>> items = List.of(historyItem("1", "1", "system.cpu.util", "0"), historyItem("2", "1", "vm.memory.util", "0"));
        List<Map<String, Object>> rows = new ArrayList<>(List.of(
                row("1", "10:03:20", 123_456_789, "30"), // out of order on purpose
                row("2", "09:50:00", 0, "40"),
                row("1", "10:01:10", 0, "10"),
                row("1", "10:01:40", 0, "20")));

        List<MetricSnapshot> snapshots = provider.minuteSnapshots(rows, items, null, TEN);

        assertEquals(List.of(at("10:01:00"), at("10:03:00")), snapshots.stream().map(MetricSnapshot::minute).toList(),
                "no 10:02 (nothing measured) and no 09:50 (before the range)");
        MetricSnapshot first = snapshots.get(0);
        assertEquals(at("10:01:40"), first.collectedAt());
        assertEquals(Map.of("CPU", 20.0), values(first.metrics()), "RAM from 09:50 is older than T - 10 minutes");
        assertEquals(1, first.sampleCount());
        assertEquals(at("10:01:40").toEpochMilli(), first.sampleClockSum());
        MetricSnapshot second = snapshots.get(1);
        assertEquals(at("10:03:20.123456"), second.collectedAt(), "T keeps the microseconds the database can hold");
        assertEquals(Map.of("CPU", 30.0), values(second.metrics()));
        assertEquals(at("10:03:20").toEpochMilli() + 123, second.sampleClockSum());
    }

    @Test
    void historyReadsTrafficTheSameWay() {
        List<Map<String, Object>> items = List.of(
                trafficItem("1", "net.if.in[\"eth0\"]", "0", "0", "bps", "10", "1:8"),
                trafficItem("2", "net.if.in[\"eth1\"]", "0", "0", "", "10"),
                trafficItem("3", "net.if.in[\"eth2\"]", "0", "0", "bps"));
        List<Map<String, Object>> rows = new ArrayList<>(List.of(
                row("1", "10:01:10", 0, "1000"), row("2", "10:01:10", 0, "100"), row("3", "10:01:10", 0, "5000000")));

        List<MetricSnapshot> snapshots = provider.minuteSnapshots(rows, items, null, TEN);

        assertEquals(Map.of("NetworkIn", 1800.0), values(snapshots.get(0).metrics()), "eth2 is a raw counter");
    }

    @Test
    void minuteEdgesAndTheStaleBoundary() {
        List<Map<String, Object>> items = List.of(historyItem("1", "1", "system.cpu.util", "0"), historyItem("2", "1", "vm.memory.util", "0"));
        List<Map<String, Object>> rows = new ArrayList<>(List.of(
                row("2", "10:00:00", 0, "40"),
                row("1", "10:09:59", 999_999_999, "10"),
                row("1", "10:10:00", 0, "20")));

        List<MetricSnapshot> snapshots = provider.minuteSnapshots(rows, items, null, at("10:05:00"));

        assertEquals(at("10:09:59.999999"), snapshots.get(0).collectedAt(), "the last nanosecond of 10:09 stays in 10:09");
        assertEquals(at("10:09:00"), snapshots.get(0).minute());
        assertEquals(at("10:10:00"), snapshots.get(1).minute());
        assertEquals(Map.of("CPU", 20.0, "Memory", 40.0), values(snapshots.get(1).metrics()), "exactly 10 minutes old is still used");
        assertEquals(2, snapshots.get(1).sampleCount());
    }

    @Test
    void fingerprintDependsOnTheSamplesNotTheirOrder() {
        List<Map<String, Object>> items = List.of(historyItem("1", "1", "system.cpu.util", "0"), historyItem("2", "1", "vm.memory.util", "0"));
        List<Map<String, Object>> rows = List.of(row("1", "10:01:10", 5, "10"), row("2", "10:01:20", 0, "40"));
        List<Map<String, Object>> reversed = new ArrayList<>(rows);
        java.util.Collections.reverse(reversed);
        List<Map<String, Object>> otherNs = List.of(row("1", "10:01:10", 6, "10"), row("2", "10:01:20", 0, "40"));

        long fingerprint = provider.minuteSnapshots(new ArrayList<>(rows), items, null, TEN).get(0).sampleFingerprint();

        assertEquals(fingerprint, provider.minuteSnapshots(reversed, items, null, TEN).get(0).sampleFingerprint());
        assertTrue(fingerprint != provider.minuteSnapshots(new ArrayList<>(otherNs), items, null, TEN).get(0).sampleFingerprint());
    }

    @Test
    void historyIsReadFromTenMinutesEarlierAndAFullPageIsSplit() {
        ZabbixClient client = mock(ZabbixClient.class);
        ZabbixMonitoringProvider history = new ZabbixMonitoringProvider(client);
        history.historyLimit = 2;
        Instant deadline = Instant.now().plusSeconds(60);
        when(client.getItems(any(), any(), any(Instant.class), any(String[].class))).thenReturn(List.of(
                historyItem("1", "1", "system.cpu.util", "0"), historyItem("2", "1", "vm.memory.util", "3"),
                historyItem("3", "1", "vfs.fs.size[/,pused]", "0"), historyItem("4", "1", "agent.version", "1")));
        when(client.getHistory(any(), any(), eq(0), eq(at("09:50:00")), eq(at("10:10:00")), eq(2), eq(deadline)))
                .thenReturn(List.of(row("1", "09:55:00", 0, "1"), row("1", "10:05:00", 0, "2"))); // full page: split
        when(client.getHistory(any(), any(), eq(0), eq(at("09:50:00")), eq(at("10:00:00")), eq(2), eq(deadline)))
                .thenReturn(List.of(row("3", "09:56:00", 0, "70")));
        when(client.getHistory(any(), any(), eq(0), eq(at("10:00:00")), eq(at("10:10:00")), eq(2), eq(deadline)))
                .thenReturn(List.of(row("1", "10:05:00", 0, "25")));
        when(client.getHistory(any(), any(), eq(3), eq(at("09:50:00")), eq(at("10:10:00")), eq(2), eq(deadline)))
                .thenReturn(List.of(row("2", "10:05:30", 0, "60")));

        AtomicLong rowsRead = new AtomicLong();
        MetricHistory result = history.getMetricHistory(UUID.randomUUID(), List.of("1"), TEN, at("10:10:00"), deadline, rowsRead::addAndGet);

        List<MetricSnapshot> snapshots = result.snapshotsByResource().get("1");
        assertEquals(List.of(at("10:05:00")), snapshots.stream().map(MetricSnapshot::minute).toList());
        assertEquals(Map.of("CPU", 25.0, "Memory", 60.0, "Disk", 70.0), values(snapshots.get(0).metrics()),
                "disk measured at 09:56, before the range, still counts at T = 10:05:30");
        assertEquals(5, rowsRead.get(), "the full page that was split counts too: it was read (§8)");
        verify(client).getComponentPercentItems(any(), eq(List.of()), eq(deadline), eq("cpu"), eq("memory"), eq("storage"));
        verify(client, never()).getHistory(any(), any(), eq(1), any(), any(), anyInt(), any());
    }

    @Test
    void historyOfAHostWithoutStandardKeysUsesTheTaggedItems() {
        ZabbixClient client = mock(ZabbixClient.class);
        ZabbixMonitoringProvider history = new ZabbixMonitoringProvider(client);
        Instant deadline = Instant.now().plusSeconds(60);
        Map<String, Object> memory = new HashMap<>(historyItem("9", "2", "vendor.mem", "0"));
        memory.put("name", "Memory usage");
        memory.put("tags", List.of(Map.of("tag", "component", "value", "memory")));
        when(client.getItems(any(), any(), any(Instant.class), any(String[].class)))
                .thenReturn(List.of(historyItem("4", "2", "system.cpu.util", "0")));
        when(client.getComponentPercentItems(any(), eq(List.of("2")), eq(deadline), any(String[].class))).thenReturn(List.of(memory));
        when(client.getHistory(any(), any(), eq(0), any(), any(), anyInt(), any()))
                .thenReturn(List.of(row("4", "10:01:00", 0, "5"), row("9", "10:01:30", 0, "60")));

        MetricHistory result = history.getMetricHistory(UUID.randomUUID(), List.of("2"), TEN, at("10:10:00"), deadline, rows -> { });

        assertEquals(Map.of("CPU", 5.0, "Memory", 60.0), values(result.snapshotsByResource().get("2").get(0).metrics()));
        assertEquals(2, result.snapshotsByResource().get("2").get(0).sampleCount());
    }

    @Test
    void tooMuchHistoryIsLeftToTheCallerToSplit() {
        ZabbixClient client = mock(ZabbixClient.class);
        ZabbixMonitoringProvider history = new ZabbixMonitoringProvider(client);
        when(client.getItems(any(), any(), any(Instant.class), any(String[].class)))
                .thenReturn(List.of(historyItem("1", "1", "system.cpu.util", "0")));
        when(client.getHistory(any(), any(), anyInt(), any(), any(), anyInt(), any()))
                .thenReturn(List.of(row("1", "10:01:00", 0, "1"), row("1", "10:01:30", 0, "2")));
        Instant deadline = Instant.now().plusSeconds(60);

        AtomicLong rowsRead = new AtomicLong();
        history.sliceRowCap = 1;
        MetricHistoryTooLargeException overCap = assertThrows(MetricHistoryTooLargeException.class,
                () -> history.getMetricHistory(UUID.randomUUID(), List.of("1"), TEN, at("10:10:00"), deadline, rowsRead::addAndGet), "over the slice cap");
        assertEquals(2, rowsRead.get(), "rows read before the failure are counted (§8)");
        assertTrue(overCap.getMessage().contains("2 rows, more than the 1 one slice may hold"), overCap.getMessage());
        assertTrue(overCap.getMessage().contains("1 item batch(es); most rows: 1 system.cpu.util (2)"), overCap.getMessage());

        history.sliceRowCap = 50_000;
        history.historyLimit = 2; // every page is full, down to a single minute
        MetricHistoryTooLargeException oneMinute = assertThrows(MetricHistoryTooLargeException.class,
                () -> history.getMetricHistory(UUID.randomUUID(), List.of("1"), TEN, at("10:01:00").minus(java.time.Duration.ofMinutes(9)),
                        deadline, rows -> { }), "one minute that still fills a page is a configuration error");
        // §7: the minute, the total rows, the five items with the most rows and the batches
        assertTrue(oneMinute.getMessage().startsWith("minute "), oneMinute.getMessage());
        assertTrue(oneMinute.getMessage().contains("2 rows or more from 1 items in one request (limit 2); 1 item batch(es); most rows: 1 system.cpu.util (2)"),
                oneMinute.getMessage());
    }

    @Test
    void itemSetFingerprintChangesOnlyWhenTheItemsDo() {
        ZabbixClient client = mock(ZabbixClient.class);
        ZabbixMonitoringProvider provider = new ZabbixMonitoringProvider(client);
        Instant deadline = Instant.now().plusSeconds(60);
        List<Map<String, Object>> items = List.of(historyItem("1", "1", "system.cpu.util", "0"), historyItem("2", "1", "vm.memory.util", "3"));
        when(client.getItems(any(), any(), eq(deadline), any(String[].class))).thenReturn(items);
        long first = provider.getMetricItemFingerprints(UUID.randomUUID(), List.of("1"), deadline).get("1");

        when(client.getItems(any(), any(), eq(deadline), any(String[].class))).thenReturn(List.of(items.get(1), items.get(0)));
        assertEquals(first, provider.getMetricItemFingerprints(UUID.randomUUID(), List.of("1"), deadline).get("1"), "order does not matter");

        when(client.getItems(any(), any(), eq(deadline), any(String[].class)))
                .thenReturn(List.of(items.get(0), items.get(1), historyItem("3", "1", "vfs.fs.size[/,pused]", "0")));
        assertTrue(first != provider.getMetricItemFingerprints(UUID.randomUUID(), List.of("1"), deadline).get("1"), "a new item changes it");
    }

    /** Test Health shows the reason (item 4): Zabbix errors go up with a label, anything else without its message. */
    @Test
    void testConnectionThrowsALabelledZabbixError() {
        ZabbixClient client = mock(ZabbixClient.class);
        when(client.testConnection(any())).thenThrow(new ZabbixApiException(ZabbixApiException.Kind.AUTH, "user.login failed: Incorrect user name or password"));

        ZabbixApiException e = assertThrows(ZabbixApiException.class, () -> new ZabbixMonitoringProvider(client).testConnection(UUID.randomUUID()));

        assertEquals("Sign-in failed: user.login failed: Incorrect user name or password", e.getMessage());
        assertEquals(ZabbixApiException.Kind.AUTH, e.getKind());
    }

    @Test
    void testConnectionLabelsALimitedRequest() {
        ZabbixClient client = mock(ZabbixClient.class);
        when(client.testConnection(any())).thenThrow(new ZabbixApiException(ZabbixApiException.Kind.RATE_LIMITED, "host.get: HTTP 429"));

        ZabbixApiException e = assertThrows(ZabbixApiException.class, () -> new ZabbixMonitoringProvider(client).testConnection(UUID.randomUUID()));

        assertEquals("Too many requests: host.get: HTTP 429", e.getMessage());
    }

    @Test
    void testConnectionNeverShowsTheMessageOfAnUnexpectedError() {
        ZabbixClient client = mock(ZabbixClient.class);
        when(client.testConnection(any())).thenThrow(new IllegalArgumentException("bad JSON near {\"token\":\"s3cr3t\""));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> new ZabbixMonitoringProvider(client).testConnection(UUID.randomUUID()));

        assertFalse(e.getMessage().contains("s3cr3t"), e.getMessage());
        assertTrue(e.getMessage().contains("IllegalArgumentException"));
    }

    // ── Zabbix data cases (2026-10-21, low risk): HOST-02, HOST-13/FMT-02, HIST-10, PROB-09 ──

    /** HOST-02: a host without a visible name is shown by its technical name. */
    @Test
    void aHostWithoutAVisibleNameIsShownByItsTechnicalName() {
        for (String visible : Arrays.asList("", null)) {
            Map<String, Object> host = new HashMap<>(Map.of("hostid", "7", "host", "srv-07", "status", "0", "interfaces", List.of()));
            host.put("name", visible);
            assertEquals("srv-07", provider.toResource(host).getName(), "name " + visible);
        }
    }

    /** HOST-13/FMT-02: numbers sent as JSON numbers instead of Zabbix's usual strings read the same. */
    @Test
    void numbersSentAsJsonNumbersReadLikeStrings() {
        Map<String, Object> agent = Map.of("type", 1, "main", 1, "available", 1, "ip", "10.0.0.7", "dns", "");
        DiscoveredResource host = provider.toResource(Map.of("hostid", 10084, "host", "srv", "name", "srv", "status", 0,
                "active_available", 1, "interfaces", List.of(agent)));

        assertEquals("10084", host.getExternalId());
        assertEquals("ONLINE", host.getRawProperties().get("status"));
        assertEquals(true, host.getRawProperties().get("monitored"));
        assertEquals("SERVER", host.getType());
        assertEquals("10.0.0.7", host.getRawProperties().get("ipAddress"));

        NormalizedAlert alert = ZabbixMonitoringProvider.toAlert(Map.of("eventid", 501, "name", "Disk full", "severity", 4,
                "acknowledged", 1, "clock", 1700000000L, "r_eventid", 0, "r_clock", 0));
        assertEquals("501", alert.getExternalId());
        assertEquals("CRITICAL", alert.getSeverity());
        assertEquals("OPEN", alert.getStatus());
        assertTrue(alert.isAcknowledged());
        assertEquals(Instant.ofEpochSecond(1700000000L), alert.getOccurredAt());

        now(1000);
        Map<String, Object> cpu = Map.of("key_", "system.cpu.util", "lastvalue", 12.5, "lastclock", 990, "hostid", 1);
        assertEquals(Map.of("CPU", 12.5), values(provider.normalizeMetrics(List.of(cpu))));
    }

    /** HIST-10: the same history row twice (pages that overlap) gives the same snapshot as once. */
    @Test
    void aHistoryRowListedTwiceCountsOnce() {
        List<Map<String, Object>> items = List.of(historyItem("1", "1", "system.cpu.util", "0"), historyItem("2", "1", "vm.memory.util", "0"));
        List<Map<String, Object>> once = List.of(row("1", "10:01:10", 5, "10"), row("2", "10:01:20", 0, "40"));
        List<Map<String, Object>> twice = new ArrayList<>(once);
        twice.add(row("1", "10:01:10", 5, "10"));

        MetricSnapshot expected = provider.minuteSnapshots(new ArrayList<>(once), items, null, TEN).get(0);
        List<MetricSnapshot> got = provider.minuteSnapshots(twice, items, null, TEN);

        assertEquals(1, got.size());
        assertEquals(expected.sampleCount(), got.get(0).sampleCount());
        assertEquals(expected.sampleFingerprint(), got.get(0).sampleFingerprint());
        assertEquals(expected.sampleClockSum(), got.get(0).sampleClockSum());
        assertEquals(values(expected.metrics()), values(got.get(0).metrics()));
    }

    /** PROB-09: a problem that got no host (its trigger was gone by the trigger.get call) is dropped, never guessed. */
    @Test
    void aProblemWithoutAHostIsDropped() {
        ZabbixClient client = mock(ZabbixClient.class);
        Map<String, Object> orphan = new HashMap<>(Map.of("eventid", "502", "objectid", "999", "name", "Gone", "severity", "3",
                "r_eventid", "0", "hostids", List.of()));
        Map<String, Object> owned = new HashMap<>(Map.of("eventid", "501", "objectid", "100", "name", "Disk full", "severity", "4",
                "r_eventid", "0", "hostids", List.of("10")));
        when(client.getProblems(any(), any(), any())).thenReturn(List.of(orphan, owned));

        Map<String, List<NormalizedAlert>> alerts = new ZabbixMonitoringProvider(client).getAlertsBatch(UUID.randomUUID(), List.of("10", "20"));

        assertEquals(java.util.Set.of("10"), alerts.keySet());
        assertEquals(List.of("501"), alerts.get("10").stream().map(NormalizedAlert::getExternalId).toList());
    }

    // ── Zabbix data cases (2026-10-21, worth fixing): PROB-06, HIST-08, HIST-09 ──

    /** PROB-06: a problem without r_eventid (field missing) is still open; only a recovery time or recovery event closes it. */
    @Test
    void aProblemWithoutRecoveryFieldsIsStillOpen() {
        Map<String, Object> open = Map.of("eventid", "501", "name", "Disk full", "severity", "4", "clock", "1700000000");
        assertEquals("OPEN", ZabbixMonitoringProvider.toAlert(open).getStatus(), "nothing says it recovered");

        Map<String, Object> recoveredByTime = new HashMap<>(open);
        recoveredByTime.put("r_clock", "1700000600");
        assertEquals("RESOLVED", ZabbixMonitoringProvider.toAlert(recoveredByTime).getStatus());

        Map<String, Object> recoveredByEvent = new HashMap<>(open);
        recoveredByEvent.put("r_eventid", "502");
        assertEquals("RESOLVED", ZabbixMonitoringProvider.toAlert(recoveredByEvent).getStatus());
    }

    /**
     * HIST-08/09: a history row whose time is not a number, or that names an item nobody asked for, is skipped and the other
     * rows still make their snapshots. A row without ns counts as ns 0.
     */
    @Test
    void oddHistoryRowsAreSkippedAndTheOthersStillCount() {
        ZabbixClient client = mock(ZabbixClient.class);
        ZabbixMonitoringProvider history = new ZabbixMonitoringProvider(client);
        Instant deadline = Instant.now().plusSeconds(60);
        when(client.getItems(any(), any(), any(Instant.class), any(String[].class))).thenReturn(List.of(historyItem("1", "1", "system.cpu.util", "0")));
        Map<String, Object> noNs = new HashMap<>(row("1", "10:02:10", 0, "30"));
        noNs.remove("ns");
        when(client.getHistory(any(), any(), eq(0), any(), any(), anyInt(), eq(deadline))).thenReturn(new ArrayList<>(List.of(
                row("1", "10:01:10", 0, "10"),
                Map.of("itemid", "1", "clock", "not-a-time", "ns", "0", "value", "99"),
                row("999", "10:01:20", 0, "50"), // an item that was not asked for
                noNs)));

        MetricHistory result = history.getMetricHistory(UUID.randomUUID(), List.of("1"), TEN, at("10:10:00"), deadline, n -> { });

        List<MetricSnapshot> snapshots = result.snapshotsByResource().get("1");
        assertEquals(List.of(at("10:01:00"), at("10:02:00")), snapshots.stream().map(MetricSnapshot::minute).toList());
        assertEquals(Map.of("CPU", 10.0), values(snapshots.get(0).metrics()));
        assertEquals(Map.of("CPU", 30.0), values(snapshots.get(1).metrics()));
        assertEquals(at("10:02:10"), snapshots.get(1).collectedAt(), "no ns: 0");
    }

    /**
     * HOST-08: the address is the one Zabbix connects to. An interface reached by DNS name may still carry an old IP (the
     * host form's default 127.0.0.1, say), which is not where the host is; the other field is used only when the chosen
     * one is empty. Without useip (never from Zabbix, which always sends it) the IP comes first, as before.
     */
    @Test
    void theAddressIsTheOneZabbixConnectsTo() {
        assertEquals("web01.corp.local", address(Map.of("type", "1", "main", "1", "useip", "0", "ip", "127.0.0.1", "dns", "web01.corp.local")));
        assertEquals("10.0.0.5", address(Map.of("type", "1", "main", "1", "useip", "1", "ip", "10.0.0.5", "dns", "web01.corp.local")));
        assertEquals("10.0.0.6", address(Map.of("type", "1", "main", "1", "useip", "0", "ip", "10.0.0.6", "dns", "")), "no DNS name: the IP");
        assertEquals("db01", address(Map.of("type", "1", "main", "1", "useip", "1", "ip", "", "dns", "db01")), "no IP: the DNS name");
    }

    private String address(Map<String, Object> agentInterface) {
        Map<String, Object> host = Map.of("hostid", "9", "host", "h", "status", "0", "interfaces", List.of(agentInterface));
        return (String) provider.toResource(host).getRawProperties().get("ipAddress");
    }

    /** PROB-10: Zabbix hides a problem during maintenance or when an operator suppresses it; the alert says so. */
    @Test
    void aSuppressedProblemSaysSo() {
        Map<String, Object> problem = Map.of("eventid", "1", "name", "Disk full", "severity", "4", "clock", "1700000000",
                "r_eventid", "0", "r_clock", "0");

        assertTrue(ZabbixMonitoringProvider.toAlert(with(problem, "suppressed", "1")).isSuppressed());
        assertTrue(ZabbixMonitoringProvider.toAlert(with(problem, "suppressed", 1)).isSuppressed(), "sent as a JSON number");
        assertFalse(ZabbixMonitoringProvider.toAlert(with(problem, "suppressed", "0")).isSuppressed());
        assertFalse(ZabbixMonitoringProvider.toAlert(problem).isSuppressed(), "a missing field is no suppression");
    }

    private static Map<String, Object> with(Map<String, Object> map, String key, Object value) {
        Map<String, Object> copy = new HashMap<>(map);
        copy.put(key, value);
        return copy;
    }

    /** E3: a severity outside Zabbix's 0-5, or none at all, is kept inside them instead of failing the problem. */
    @ParameterizedTest
    @CsvSource({"7, CRITICAL, 5, Disaster", "-1, INFO, 0, Not classified", "high, INFO, 0, Not classified", ", INFO, 0, Not classified"})
    void aSeverityOutsideZabbixsLevelsStaysInsideThem(String sent, String expected, String level, String label) {
        Map<String, Object> problem = new HashMap<>(Map.of("eventid", "1", "name", "Odd severity", "clock", "1700000000"));
        if (sent != null) {
            problem.put("severity", sent);
        }

        NormalizedAlert alert = ZabbixMonitoringProvider.toAlert(problem);

        assertEquals(expected, alert.getSeverity());
        assertEquals(level, alert.getProviderSeverity());
        assertEquals(label, alert.getProviderSeverityLabel());
    }
}
