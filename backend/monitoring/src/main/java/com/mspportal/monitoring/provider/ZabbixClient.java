package com.mspportal.monitoring.provider;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.integrationcore.credential.ProviderCredentialManager;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.entity.ProviderCredential;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import com.mspportal.monitoring.provider.ZabbixApiException.Kind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Transport for the Zabbix JSON-RPC API: version detection, authentication, batched reads,
 * error classification and retries. Turning Zabbix data into MSP models is the job of
 * {@link ZabbixMonitoringProvider}.
 */
@Component
public class ZabbixClient {

    private static final Logger log = LoggerFactory.getLogger(ZabbixClient.class);
    private static final int MAX_ATTEMPTS = 3; // first call + 2 retries, network/server errors and HTTP 429 only
    private static final int HISTORY_ATTEMPTS = 2; // keeps a history read inside the lease TTL (docs/THIET_KE_METRIC_1_PHUT.md §11)
    private static final long MIN_ATTEMPT_MILLIS = 2000; // no attempt, retry included, with less time left than this
    private static final List<String> HOST_OUTPUT = List.of("hostid", "host", "name", "status", "maintenance_status", "active_available");
    private static final List<String> INTERFACE_OUTPUT = List.of("interfaceid", "ip", "dns", "useip", "type", "main", "available", "error");
    private static final List<String> ITEM_OUTPUT = List.of("itemid", "hostid", "name", "key_", "type", "value_type", "units", "lastvalue", "lastclock", "state", "status");
    private static final List<String> HISTORY_OUTPUT = List.of("itemid", "clock", "ns", "value");
    private static final List<String> PROBLEM_OUTPUT = List.of("eventid", "objectid", "clock", "name", "severity", "acknowledged", "r_eventid", "r_clock", "suppressed");

    private final ProviderCredentialManager credentialManager;
    private final ProviderConnectionRepository connectionRepository;
    final DeadlineRequestFactory requestFactory = new DeadlineRequestFactory(); // tests shorten its timeouts
    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    long retryBackoffMillis = 1000; // tests set 0
    /** TO-18: Test Health gives up after this, whatever the network does (was up to ~93 s); tests shorten it. */
    Duration testHealthDeadline = Duration.ofSeconds(30);

    public ZabbixClient(ProviderCredentialManager credentialManager,
                        ProviderConnectionRepository connectionRepository,
                        RestTemplateBuilder restTemplateBuilder) {
        this.credentialManager = credentialManager;
        this.connectionRepository = connectionRepository;
        this.restTemplate = restTemplateBuilder.requestFactory(() -> requestFactory).build();
    }

    /** Opens a fresh session and makes one authenticated read. Returns the Zabbix version. */
    public String testConnection(UUID connectionId) {
        sessions.remove(connectionId);
        Instant deadline = Instant.now().plus(testHealthDeadline);
        call(connectionId, "host.get", Map.of("output", List.of("hostid"), "limit", 1), deadline, MAX_ATTEMPTS);
        String version = session(connectionId, deadline).version();
        connectionRepository.recordProviderVersion(connectionId, version);
        return version;
    }

    /**
     * Hosts with their interfaces. groupIds limits the scope when a connection covers part of a shared Zabbix;
     * null means the scope saved on the connection: its host groups, every group, or no host at all.
     */
    public List<Map<String, Object>> getHosts(UUID connectionId, Collection<String> groupIds) {
        return getHosts(connectionId, groupIds, null);
    }

    /** As above, cut at the deadline (null = no deadline). */
    public List<Map<String, Object>> getHosts(UUID connectionId, Collection<String> groupIds, Instant deadline) {
        if (groupIds == null) {
            ProviderConnection connection = connectionRepository.findByIdNative(connectionId).orElse(null);
            if (connection != null && connection.readsNoHost()) {
                return List.of(); // its groups all went to other connections: without groupids Zabbix would answer every host
            }
            groupIds = connection == null || connection.getScopeGroupIds() == null || connection.getScopeGroupIds().isBlank()
                    ? List.of() : List.of(connection.getScopeGroupIds().split(","));
            requireVisible(connectionId, groupIds, deadline);
        }
        Map<String, Object> params = new HashMap<>();
        params.put("output", HOST_OUTPUT);
        params.put("selectInterfaces", INTERFACE_OUTPUT);
        if (groupIds != null && !groupIds.isEmpty()) {
            params.put("groupids", groupIds);
        }
        return list("host.get", call(connectionId, "host.get", params, deadline, MAX_ATTEMPTS));
    }

    /**
     * The saved scope must still be readable: hostgroup.get answers only groups the account can read, and host.get
     * quietly leaves out the hosts of the others, which would then look deleted (§9). A group that was deleted looks
     * the same and also needs someone to fix the scope.
     */
    private void requireVisible(UUID connectionId, Collection<String> scope, Instant deadline) {
        if (scope.isEmpty()) {
            return;
        }
        java.util.Set<String> visible = new java.util.HashSet<>();
        list("hostgroup.get", call(connectionId, "hostgroup.get", Map.of("output", List.of("groupid"), "groupids", scope), deadline, MAX_ATTEMPTS))
                .forEach(group -> visible.add(String.valueOf(group.get("groupid"))));
        List<String> missing = scope.stream().filter(id -> !visible.contains(id)).toList();
        if (!missing.isEmpty()) {
            throw new com.mspportal.integrationcore.exception.HostScopeUnreadableException("Host groups " + String.join(", ", missing)
                    + " of the connection's scope are no longer visible to the API account (no read permission, or deleted)");
        }
    }

    /** Host groups the credential can read, for choosing a connection's scope. */
    public List<Map<String, Object>> getHostGroups(UUID connectionId) {
        return list("hostgroup.get", call(connectionId, "hostgroup.get", Map.of("output", List.of("groupid", "name"), "sortfield", "name")));
    }

    /** Supported items of monitored hosts, for all given hosts in one call; keyPrefixes, when given, limit the keys. */
    public List<Map<String, Object>> getItems(UUID connectionId, Collection<String> hostIds, String... keyPrefixes) {
        return getItems(connectionId, hostIds, null, keyPrefixes);
    }

    /** As above, cut at the deadline (null = no deadline). */
    public List<Map<String, Object>> getItems(UUID connectionId, Collection<String> hostIds, Instant deadline, String... keyPrefixes) {
        if (hostIds.isEmpty()) {
            return List.of();
        }
        Map<String, Object> params = new HashMap<>();
        params.put("hostids", hostIds);
        params.put("output", ITEM_OUTPUT);
        params.put("monitored", true);
        params.put("filter", Map.of("state", 0)); // 0 = normal, skips unsupported items
        params.put("selectPreprocessing", List.of("type", "params")); // how a traffic value became a rate
        if (keyPrefixes.length > 0) {
            params.put("search", Map.of("key_", List.of(keyPrefixes)));
            params.put("startSearch", true);
            params.put("searchByAny", true); // without it Zabbix ANDs the patterns of one field and returns nothing
        }
        return list("item.get", call(connectionId, "item.get", params, deadline, MAX_ATTEMPTS));
    }

    /**
     * Supported items in percent whose "component" tag is one of the given values, with their tags. Feeds the metric
     * fallback for templates whose keys the rules do not know; item tags exist since Zabbix 5.4.
     */
    public List<Map<String, Object>> getComponentPercentItems(UUID connectionId, Collection<String> hostIds, String... components) {
        return getComponentPercentItems(connectionId, hostIds, null, components);
    }

    /** As above, cut at the deadline (null = no deadline). */
    public List<Map<String, Object>> getComponentPercentItems(UUID connectionId, Collection<String> hostIds, Instant deadline,
                                                              String... components) {
        if (hostIds.isEmpty()) {
            return List.of();
        }
        Map<String, Object> params = new HashMap<>();
        params.put("hostids", hostIds);
        params.put("output", ITEM_OUTPUT);
        params.put("selectTags", List.of("tag", "value"));
        params.put("monitored", true);
        params.put("filter", Map.of("state", 0, "units", "%"));
        params.put("evaltype", 2); // 2 = Or: any of the components
        params.put("tags", java.util.Arrays.stream(components)
                .map(component -> Map.of("tag", "component", "value", component, "operator", 1)) // 1 = equals
                .toList());
        return list("item.get", call(connectionId, "item.get", params, deadline, MAX_ATTEMPTS));
    }

    /**
     * Values of items that share one value type (0 float, 3 unsigned), for [from, to) in whole seconds, oldest first.
     * time_till is inclusive, so it is to - 1 s and a value at exactly {@code to} belongs to the next range (§7).
     * A result of {@code limit} rows may be cut short: the caller splits the range.
     */
    public List<Map<String, Object>> getHistory(UUID connectionId, Collection<String> itemIds, int valueType,
                                                Instant from, Instant to, int limit, Instant deadline) {
        if (itemIds.isEmpty()) {
            return List.of();
        }
        Map<String, Object> params = new HashMap<>();
        params.put("output", HISTORY_OUTPUT);
        params.put("history", valueType);
        params.put("itemids", itemIds);
        params.put("time_from", from.getEpochSecond());
        params.put("time_till", to.getEpochSecond() - 1);
        params.put("sortfield", "clock");
        params.put("sortorder", "ASC");
        params.put("limit", limit);
        return list("history.get", call(connectionId, "history.get", params, deadline, HISTORY_ATTEMPTS));
    }

    /**
     * Current and recently resolved problems of the given hosts. problem.get cannot return hosts,
     * so each problem gets a "hostids" list, from one extra trigger.get call when several hosts are asked.
     */
    public List<Map<String, Object>> getProblems(UUID connectionId, Collection<String> hostIds) {
        return getProblems(connectionId, hostIds, null);
    }

    /** As above, cut at the deadline (null = no deadline). */
    public List<Map<String, Object>> getProblems(UUID connectionId, Collection<String> hostIds, Instant deadline) {
        if (hostIds.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> problems = list("problem.get", call(connectionId, "problem.get", Map.of(
                "hostids", hostIds, "recent", true, "output", PROBLEM_OUTPUT), deadline, MAX_ATTEMPTS));
        List<String> single = hostIds.size() == 1 ? List.copyOf(hostIds) : null;
        Map<String, List<String>> byTrigger = single != null || problems.isEmpty()
                ? Map.of() : hostsByTrigger(connectionId, problems, deadline);
        for (Map<String, Object> problem : problems) {
            problem.put("hostids", single != null ? single
                    : byTrigger.getOrDefault(String.valueOf(problem.get("objectid")), List.of()));
        }
        return problems;
    }

    private Map<String, List<String>> hostsByTrigger(UUID connectionId, List<Map<String, Object>> problems, Instant deadline) {
        Set<String> triggerIds = new HashSet<>();
        problems.forEach(p -> triggerIds.add(String.valueOf(p.get("objectid"))));
        Map<String, List<String>> result = new HashMap<>();
        for (Map<String, Object> trigger : list("trigger.get", call(connectionId, "trigger.get", Map.of(
                "triggerids", triggerIds, "output", List.of("triggerid"), "selectHosts", List.of("hostid")), deadline, MAX_ATTEMPTS))) {
            result.put(String.valueOf(trigger.get("triggerid")),
                    list("trigger.get hosts", trigger.get("hosts")).stream().map(h -> String.valueOf(h.get("hostid"))).toList());
        }
        return result;
    }

    /** One JSON-RPC call. A user.login session that has expired is renewed once; API tokens are never retried. */
    Object call(UUID connectionId, String method, Object params) {
        return call(connectionId, method, params, null, MAX_ATTEMPTS);
    }

    /** As above with a deadline (null = none) that also bounds a new login, and at most maxAttempts tries per request. */
    Object call(UUID connectionId, String method, Object params, Instant deadline, int maxAttempts) {
        Session session = session(connectionId, deadline);
        try {
            return send(session.url(), method, params, session, deadline, maxAttempts);
        } catch (ZabbixApiException e) {
            if (e.getKind() != Kind.AUTH || session.apiToken()) {
                throw e;
            }
            log.info("Zabbix session for connection {} expired, logging in again", connectionId);
            sessions.remove(connectionId);
            Session fresh = session(connectionId, deadline);
            return send(fresh.url(), method, params, fresh, deadline, maxAttempts);
        }
    }

    /** Reuses the cached session only while the connection's URL and secret are what it was opened with. */
    private Session session(UUID connectionId, Instant deadline) {
        ProviderConnection connection = connectionRepository.findByIdNative(connectionId)
                .orElseThrow(() -> new IllegalArgumentException("Connection not found: " + connectionId));
        String secret = credentialManager.getCredential(connectionId).map(ProviderCredential::getSecretValue)
                .orElseThrow(() -> new ZabbixApiException(Kind.AUTH, "No credential configured for connection " + connectionId));
        String openedWith = connection.getBaseUrl() + "\n" + secret; // memory only, never logged
        Session session = sessions.get(connectionId);
        if (session == null || !session.openedWith().equals(openedWith)) {
            session = openSession(connectionId, connection, secret, openedWith, deadline);
            sessions.put(connectionId, session);
        }
        return session;
    }

    private Session openSession(UUID connectionId, ProviderConnection connection, String secret, String openedWith,
                                Instant deadline) {
        Credential parsed = parseCredential(secret);
        String url = apiUrl(connection.getBaseUrl());
        String version = version(send(url, "apiinfo.version", List.of(), null, deadline, MAX_ATTEMPTS)); // only allowed without auth
        // The Authorization header exists since 6.4; the body "auth" property was removed in 7.2.
        boolean bearer = atLeast(version, 6, 4);
        String token = parsed.apiToken() != null ? parsed.apiToken()
                : String.valueOf(send(url, "user.login", Map.of("username", parsed.username(), "password", parsed.password()), null,
                        deadline, MAX_ATTEMPTS));
        log.info("Zabbix {} at {} for connection {} ({}, {})", version, url, connectionId,
                parsed.apiToken() != null ? "API token" : "user.login", bearer ? "Bearer header" : "auth property");
        return new Session(url, version, bearer, token, parsed.apiToken() != null, openedWith);
    }

    private Object send(String url, String method, Object params, Session auth, Instant deadline, int maxAttempts) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        body.put("method", method);
        body.put("params", params);
        body.put("id", 1);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (auth != null && auth.bearer()) {
            headers.setBearerAuth(auth.token());
        } else if (auth != null) {
            body.put("auth", auth.token());
        }
        HttpEntity<Map<String, Object>> request = new HttpEntity<>(body, headers);
        if (deadline != null && millisLeft(deadline) < MIN_ATTEMPT_MILLIS) {
            throw new ZabbixApiException(Kind.DEADLINE, method + ": too little time left before the deadline");
        }
        for (int attempt = 1; ; attempt++) {
            ZabbixApiException failure;
            try {
                return result(method, requestFactory.withDeadline(deadline, () -> restTemplate.postForObject(url, request, Map.class)));
            } catch (ZabbixApiException e) {
                failure = e;
            } catch (RestClientException e) {
                failure = classify(method, e);
            }
            if (deadline != null && millisLeft(deadline) <= 0) {
                // whatever the error looks like, it may come from the request being stopped at the deadline
                throw new ZabbixApiException(Kind.DEADLINE, method + ": stopped at the deadline", failure);
            }
            if (!failure.isTransient() || attempt == maxAttempts) {
                throw failure;
            }
            long backoff = retryBackoffMillis * attempt;
            if (deadline != null && millisLeft(deadline) - backoff < MIN_ATTEMPT_MILLIS) {
                throw new ZabbixApiException(Kind.DEADLINE, method + ": no time left to retry", failure);
            }
            log.warn("Zabbix {} attempt {} failed, retrying: {}", method, attempt, failure.getMessage());
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw failure;
            }
        }
    }

    private static long millisLeft(Instant deadline) {
        return Duration.between(Instant.now(), deadline).toMillis();
    }

    private static Object result(String method, Map<?, ?> response) {
        if (response == null) {
            throw new ZabbixApiException(Kind.SERVER, method + " returned an empty response");
        }
        if (response.get("error") instanceof Map<?, ?> error) {
            throw ZabbixApiException.fromError(method, error);
        }
        return response.get("result");
    }

    private static ZabbixApiException classify(String method, RestClientException e) {
        if (e instanceof ResourceAccessException) {
            return new ZabbixApiException(Kind.NETWORK, method + ": " + e.getMessage(), e);
        }
        if (e instanceof HttpStatusCodeException http && http.getStatusCode().is5xxServerError()) {
            return new ZabbixApiException(Kind.SERVER, method + ": HTTP " + http.getStatusCode().value(), e);
        }
        if (e instanceof HttpStatusCodeException http && http.getStatusCode().value() == 429) {
            // without the body: a proxy's error page, which would reach last_error and the device data detail
            return new ZabbixApiException(Kind.RATE_LIMITED, method + ": HTTP 429 Too Many Requests: Zabbix or a proxy in front of it is limiting requests", e);
        }
        // A 4xx or a body that is not JSON-RPC usually means the base URL does not point at Zabbix.
        return new ZabbixApiException(Kind.INVALID_REQUEST, method + ": " + e.getMessage() + " (check the base URL)", e);
    }

    /** Accepts {"token": ...}, {"username": ..., "password": ...}, "user:password" (current UI format) or a bare API token. */
    Credential parseCredential(String secret) {
        String value = secret == null ? "" : secret.trim();
        if (value.isEmpty()) {
            throw new ZabbixApiException(Kind.AUTH, "Credential is empty");
        }
        if (value.startsWith("{")) {
            try {
                JsonNode json = objectMapper.readTree(value);
                if (json.hasNonNull("token")) {
                    return new Credential(json.get("token").asText(), null, null);
                }
                return new Credential(null, json.path("username").asText(""), json.path("password").asText(""));
            } catch (JsonProcessingException e) {
                // the parser message can quote the secret, so it is not passed on
                throw new ZabbixApiException(Kind.AUTH, "Credential JSON is invalid");
            }
        }
        int colon = value.indexOf(':');
        return colon > 0
                ? new Credential(null, value.substring(0, colon), value.substring(colon + 1))
                : new Credential(value, null, null);
    }

    static String apiUrl(String baseUrl) {
        String url = baseUrl == null ? "" : baseUrl.trim();
        if (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url.endsWith("/api_jsonrpc.php") ? url : url + "/api_jsonrpc.php";
    }

    /**
     * The version is how the client picks its auth style, so only a real one ("7.0.31", "7.4.0rc1": a string starting
     * with major.minor) opens a session. Anything else means the URL does not answer like Zabbix.
     */
    static String version(Object result) {
        if (result instanceof String version && version.matches("\\d+\\.\\d+(\\..*)?")) {
            return version;
        }
        String got = result == null ? "no result"
                : result instanceof String s ? "'" + s.substring(0, Math.min(s.length(), 20)) + "'" : "a " + result.getClass().getSimpleName();
        throw new ZabbixApiException(Kind.INVALID_REQUEST, "apiinfo.version returned " + got + " instead of a Zabbix version (check the base URL)");
    }

    /** For a version that {@link #version} accepted. */
    static boolean atLeast(String version, int major, int minor) {
        String[] parts = version.split("\\.");
        int actualMajor = Integer.parseInt(parts[0]);
        int actualMinor = Integer.parseInt(parts[1].replaceAll("\\D.*", ""));
        return actualMajor > major || (actualMajor == major && actualMinor >= minor);
    }

    /**
     * A list result. Anything else is a protocol error: read as empty it would look like "Zabbix has nothing", and the
     * sync would mark every host gone and resolve every open alert.
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(String what, Object result) {
        if (result instanceof List<?> list) {
            for (Object element : list) {
                if (!(element instanceof Map<?, ?>)) { // ENV-09: a list of something else is just as unreadable
                    throw new ZabbixApiException(Kind.INVALID_REQUEST, what + " returned a list holding "
                            + (element == null ? "null" : "a " + element.getClass().getSimpleName()) + " instead of objects");
                }
            }
            return (List<Map<String, Object>>) list;
        }
        throw new ZabbixApiException(Kind.INVALID_REQUEST, what + " returned "
                + (result == null ? "no result" : "a " + result.getClass().getSimpleName()) + " instead of a list");
    }

    record Credential(String apiToken, String username, String password) {
    }

    private record Session(String url, String version, boolean bearer, String token, boolean apiToken, String openedWith) {
    }
}
