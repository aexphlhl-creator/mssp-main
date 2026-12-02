package com.mspportal.monitoring.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.integrationcore.credential.ProviderCredentialManager;
import com.mspportal.integrationcore.dto.MetricHistory;
import com.mspportal.integrationcore.dto.MetricSnapshot;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.entity.ProviderCredential;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.web.client.RestTemplateBuilder;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Runs ZabbixClient against the real lab from lab/zabbix (see its README).
 * Enable with ZABBIX_LAB_CREDENTIALS=path/to/lab/zabbix/.lab-credentials-7.0.json
 */
@EnabledIfEnvironmentVariable(named = "ZABBIX_LAB_CREDENTIALS", matches = ".+")
class ZabbixClientLabTest {

    private final UUID connectionId = UUID.randomUUID();
    private final ProviderCredentialManager credentials = mock(ProviderCredentialManager.class);
    private JsonNode lab;
    private ZabbixClient client;

    @BeforeEach
    void setUp() throws IOException {
        lab = new ObjectMapper().readTree(new File(System.getenv("ZABBIX_LAB_CREDENTIALS")));
        ProviderConnection connection = new ProviderConnection();
        connection.setBaseUrl(lab.get("baseUrl").asText());
        ProviderConnectionRepository connections = mock(ProviderConnectionRepository.class);
        when(connections.findByIdNative(connectionId)).thenReturn(Optional.of(connection));
        client = new ZabbixClient(credentials, connections, new RestTemplateBuilder());
    }

    private void secret(String value) {
        ProviderCredential credential = new ProviderCredential();
        credential.setSecretValue(value);
        when(credentials.getCredential(connectionId)).thenReturn(Optional.of(credential));
    }

    @Test
    void apiTokenReadsHostsItemsAndProblems() {
        secret(lab.get("apiToken").asText());
        assertEquals(lab.get("version").asText(), client.testConnection(connectionId));

        List<Map<String, Object>> hosts = client.getHosts(connectionId, null);
        Map<String, String> ids = hosts.stream().collect(Collectors.toMap(h -> (String) h.get("host"), h -> (String) h.get("hostid")));
        assertTrue(ids.keySet().containsAll(List.of("lab-agent-1", "lab-agent-2", "lab-offline-host")), "hosts: " + ids.keySet());
        Map<String, Object> offline = hosts.stream().filter(h -> "lab-offline-host".equals(h.get("host"))).findFirst().orElseThrow();
        assertTrue(interfaces(offline).stream().anyMatch(i -> "2".equals(i.get("available"))), "offline host should be unavailable");

        String agent1 = ids.get("lab-agent-1");
        List<Map<String, Object>> items = client.getItems(connectionId, ids.values());
        assertTrue(items.stream().anyMatch(i -> "system.cpu.util".equals(i.get("key_")) && agent1.equals(i.get("hostid"))
                && !"0".equals(i.get("lastclock"))), "CPU utilization of lab-agent-1 should have data");

        List<Map<String, Object>> problems = client.getProblems(connectionId, ids.values());
        assertTrue(problems.stream().anyMatch(p -> "Lab test value is too high".equals(p.get("name"))
                && List.of(agent1).equals(p.get("hostids"))), "problems: " + problems);
    }

    @Test
    void passwordLoginWorksToo() {
        secret(lab.get("username").asText() + ":" + lab.get("password").asText());
        assertEquals(lab.get("version").asText(), client.testConnection(connectionId));
        assertFalse(client.getHosts(connectionId, null).isEmpty());
    }

    @Test
    void lastHalfHourOfHistoryGivesMinuteSnapshots() {
        secret(lab.get("apiToken").asText());
        String agent1 = client.getHosts(connectionId, null).stream().filter(h -> "lab-agent-1".equals(h.get("host")))
                .map(h -> (String) h.get("hostid")).findFirst().orElseThrow();
        Instant to = Instant.now().truncatedTo(ChronoUnit.MINUTES);

        java.util.concurrent.atomic.AtomicLong rowsRead = new java.util.concurrent.atomic.AtomicLong();
        MetricHistory history = new ZabbixMonitoringProvider(client).getMetricHistory(connectionId, List.of(agent1),
                to.minus(Duration.ofMinutes(30)), to, Instant.now().plusSeconds(20), rowsRead::addAndGet);

        List<MetricSnapshot> snapshots = history.snapshotsByResource().getOrDefault(agent1, List.of());
        assertTrue(rowsRead.get() > 0 && snapshots.size() > 5, rowsRead.get() + " rows, " + snapshots.size() + " snapshots");
        assertTrue(snapshots.stream().allMatch(s -> s.minute().equals(s.collectedAt().truncatedTo(ChronoUnit.MINUTES))
                && s.sampleCount() > 0 && !s.minute().isBefore(to.minus(Duration.ofMinutes(30))) && s.minute().isBefore(to)));
        assertTrue(snapshots.stream().allMatch(s -> s.metrics().stream().anyMatch(m -> "CPU".equals(m.getMetricName()))),
                "lab-agent-1 polls CPU every minute");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> interfaces(Map<String, Object> host) {
        return (List<Map<String, Object>>) host.get("interfaces");
    }
}
