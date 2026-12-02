package com.mspportal.backup.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.backup.dto.CommvaultAlertsSnapshot;
import com.mspportal.backup.dto.CommvaultClientResponse;
import com.mspportal.backup.dto.CommvaultBackupJobResponse;
import com.mspportal.backup.dto.CommvaultBackupJobsResponse;
import com.mspportal.backup.dto.CommvaultConsoleAlertItem;
import com.mspportal.backup.dto.CommvaultConsoleAlertsResponse;
import com.mspportal.backup.dto.CommvaultSubclientResponse;
import com.mspportal.backup.service.CommvaultSyncLock;
import com.mspportal.integrationcore.credential.ProviderCredentialManager;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.entity.ProviderCredential;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.springframework.http.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.SSLConnectionSocketFactoryBuilder;
import org.apache.hc.client5.http.ssl.DefaultHostnameVerifier;
import org.apache.hc.core5.ssl.SSLContexts;
import org.apache.hc.core5.util.Timeout;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLContext;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** Customer Managed CommCell REST client. The configured URL may be a host, UI root, or API root. */
@Component
public class CommvaultClient {
    private static final Logger log = LoggerFactory.getLogger(CommvaultClient.class);
    private static final Duration TOKEN_LIFETIME = Duration.ofMinutes(28); // Login defaults to 30 minutes.
    public static final int DEFAULT_JOB_PAGE_SIZE = 100;
    public static final int DEFAULT_MAX_PAGES_PER_CLIENT = 50;
    public static final int DEFAULT_CONSOLE_ALERT_LIMIT = 50;
    public static final int MAX_CONSOLE_ALERT_LIMIT = 100;
    private final ProviderCredentialManager credentialManager;
    private final ProviderConnectionRepository connectionRepository;
    private final RestTemplate testRestTemplate;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final Map<UUID, CachedToken> tokenCache = new ConcurrentHashMap<>();

    private record CachedToken(String value, Instant expiresAt) {
        boolean validAt(Instant now) { return now.isBefore(expiresAt); }
    }

    @Autowired
    public CommvaultClient(ProviderCredentialManager credentialManager, ProviderConnectionRepository connectionRepository) {
        this(credentialManager, connectionRepository, null, new ObjectMapper(), Clock.systemUTC());
    }

    // Package-visible constructor for HTTP tests without a live CommCell.
    CommvaultClient(ProviderCredentialManager credentialManager, ProviderConnectionRepository connectionRepository,
                    RestTemplate restTemplate, ObjectMapper mapper, Clock clock) {
        this.credentialManager = credentialManager;
        this.connectionRepository = connectionRepository;
        this.testRestTemplate = restTemplate;
        this.mapper = mapper;
        this.clock = clock;
    }

    private <T> T withHttp(ProviderConnection connection, Function<RestTemplate, T> request) {
        if (testRestTemplate != null) return request.apply(testRestTemplate);
        try (CloseableHttpClient http = httpClient(connection)) {
            return request.apply(new RestTemplate(new HttpComponentsClientHttpRequestFactory(http)));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Could not close the Commvault HTTP client.", e);
        }
    }

    private static CloseableHttpClient httpClient(ProviderConnection connection) {
        String hostname = URI.create(apiRoot(connection.getBaseUrl())).getHost();
        try {
            SSLContext sslContext = sslContext(connection.getCommvaultTrustedCertPem());
            var tls = SSLConnectionSocketFactoryBuilder.create()
                    .setSslContext(sslContext).setHostnameVerifier(new DefaultHostnameVerifier()).build();
            var manager = PoolingHttpClientConnectionManagerBuilder.create()
                    .setDnsResolver(dnsResolver(hostname, connection.getCommvaultConnectIp()))
                    .setSSLSocketFactory(tls).build();
            var timeouts = RequestConfig.custom()
                    .setConnectTimeout(Timeout.ofSeconds(10)).setResponseTimeout(Timeout.ofSeconds(15)).build();
            return HttpClients.custom().setConnectionManager(manager).setDefaultRequestConfig(timeouts)
                    .disableRedirectHandling().build();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot configure the Commvault connection's TLS and network settings.", e);
        }
    }

    static DnsResolver dnsResolver(String hostname, String connectIp) {
        var system = SystemDefaultDnsResolver.INSTANCE;
        if (connectIp == null || connectIp.isBlank()) return system;
        return new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                return hostname.equalsIgnoreCase(host) ? new InetAddress[]{InetAddress.getByName(connectIp)} : system.resolve(host);
            }

            @Override
            public String resolveCanonicalHostname(String host) throws UnknownHostException {
                return hostname.equalsIgnoreCase(host) ? host : system.resolveCanonicalHostname(host);
            }
        };
    }

    private static SSLContext sslContext(String trustedCertPem) throws Exception {
        if (trustedCertPem == null || trustedCertPem.isBlank()) return SSLContexts.createSystemDefault();
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null);
        var certificates = CertificateFactory.getInstance("X.509")
                .generateCertificates(new ByteArrayInputStream(trustedCertPem.getBytes(StandardCharsets.US_ASCII)));
        if (certificates.isEmpty()) throw new IllegalArgumentException("No Commvault trusted certificate configured.");
        int index = 0;
        for (var certificate : certificates) trustStore.setCertificateEntry("commvault-" + index++, (X509Certificate) certificate);
        return SSLContexts.custom().loadTrustMaterial(trustStore, null).build();
    }

    public synchronized String getOrAuthenticateToken(UUID connectionId) {
        CachedToken cached = tokenCache.get(connectionId);
        if (cached != null && cached.validAt(clock.instant())) return cached.value();

        Credentials credentials = credentials(connectionId);
        ProviderConnection connection = connection(connectionId);
        String url = apiRoot(connection.getBaseUrl()) + "/Login";
        Map<String, Object> body = new HashMap<>();
        body.put("username", credentials.username());
        body.put("password", Base64.getEncoder().encodeToString(credentials.password().getBytes(StandardCharsets.UTF_8)));
        if (credentials.domain() != null) body.put("domain", credentials.domain());
        try {
            ResponseEntity<JsonNode> response = withHttp(connection, http ->
                    http.postForEntity(url, new HttpEntity<>(body, jsonHeaders()), JsonNode.class));
            JsonNode payload = response.getBody();
            String token = payload == null ? null : payload.path("token").asText(null);
            if (token == null || token.isBlank()) throw new IllegalStateException(loginFailureReason(payload));
            tokenCache.put(connectionId, new CachedToken(token, clock.instant().plus(TOKEN_LIFETIME)));
            return token;
        } catch (HttpStatusCodeException e) {
            throw new IllegalStateException("Commvault login failed with HTTP " + e.getStatusCode().value() + ".", e);
        } catch (ResourceAccessException e) {
            throw connectionFailure("login", e);
        }
    }

    private static String loginFailureReason(JsonNode payload) {
        if (payload == null) return "Commvault login returned an empty response.";
        if (payload.path("isAccountLocked").asBoolean(false)) return "Commvault account is locked.";
        JsonNode errors = payload.path("errList");
        if (errors.isArray() && !errors.isEmpty()) {
            JsonNode first = errors.get(0);
            String message = first.path("errLogMessage").asText("").replaceAll("[\\p{Cntrl}]", " ").trim();
            String code = first.path("errorCode").asText("");
            String detail = message.isBlank() ? "The server rejected the login" : message.substring(0, Math.min(message.length(), 200));
            return "Commvault login failed: " + detail + (code.isBlank() ? "." : " (error " + code + ").");
        }
        return "Commvault login returned no token.";
    }

    /** Login alone is insufficient: verify that this credential can read CommCell clients. */
    public void testConnection(UUID connectionId) {
        // The user may have just replaced the stored credential; do not accept a previous login as proof.
        invalidateToken(connectionId);
        JsonNode response = get(connectionId, "/Client");
        if (response == null || !response.path("clientProperties").isArray()) {
            throw new IllegalStateException("Commvault Client API returned an unexpected response.");
        }
    }

    /** Discover clients visible to this connection's credential without importing them into MSP_V2. */
    public List<CommvaultClientResponse> listClients(UUID connectionId) {
        JsonNode response = get(connectionId, "/Client");
        JsonNode properties = response == null ? null : response.path("clientProperties");
        if (properties == null || !properties.isArray()) {
            throw new IllegalStateException("Commvault Client API returned an unexpected response.");
        }
        List<CommvaultClientResponse> clients = new ArrayList<>();
        for (JsonNode property : properties) {
            JsonNode entity = property.path("client").path("clientEntity");
            if (entity.isMissingNode()) entity = property.path("clientEntity");
            String id = entity.path("clientId").asText("").trim();
            String name = entity.path("clientName").asText("").trim();
            if (id.isEmpty() || name.isEmpty()) {
                throw new IllegalStateException("Commvault Client API returned a client without an ID or name.");
            }
            clients.add(new CommvaultClientResponse(
                    id, name, entity.path("displayName").asText(name),
                    entity.path("hostName").asText(""), entity.path("clientGUID").asText("")));
        }
        return List.copyOf(clients);
    }

    /** Inspect backup subclients of one discovered client; no portal records are created. */
    public List<CommvaultSubclientResponse> listSubclients(UUID connectionId, String clientId) {
        if (clientId == null || !clientId.matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("Commvault client ID must be a positive number.");
        }
        JsonNode response = get(connectionId, "/Subclient?clientId=" + clientId);
        JsonNode properties = response == null ? null : response.path("subClientProperties");
        if (properties == null || !properties.isArray()) {
            throw new IllegalStateException("Commvault Subclient API returned an unexpected response.");
        }
        List<CommvaultSubclientResponse> subclients = new ArrayList<>();
        for (JsonNode property : properties) {
            JsonNode entity = property.path("subClientEntity");
            String id = entity.path("subclientId").asText("").trim();
            String name = entity.path("subclientName").asText("").trim();
            String returnedClientId = entity.path("clientId").asText("").trim();
            if (id.isEmpty() || name.isEmpty() || !clientId.equals(returnedClientId)) {
                throw new IllegalStateException("Commvault Subclient API returned an invalid subclient for this client.");
            }
            subclients.add(new CommvaultSubclientResponse(id, name, returnedClientId,
                    entity.path("backupsetName").asText(""), entity.path("appName").asText(""),
                    entity.path("instanceName").asText("")));
        }
        return List.copyOf(subclients);
    }

    public static boolean isBackupJob(String type) {
        if (type == null || type.isBlank()) return false;
        String lower = type.trim().toLowerCase();
        return lower.endsWith("backup");
    }

    /** Preview backup executions from the last seven days; Commvault returns at most its first page (100). */
    public CommvaultBackupJobsResponse listBackupJobs(UUID connectionId, String clientId) {
        if (clientId == null || !clientId.matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("Commvault client ID must be a positive number.");
        }
        JsonNode response = get(connectionId,
                "/Job?clientId=" + clientId + "&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup");
        JsonNode entries = response == null ? null : response.path("jobs");
        int totalRecords = response == null ? -1 : response.path("totalRecordsWithoutPaging").asInt(-1);
        // Some CommCells omit the jobs array when there are no matching jobs.
        if ((entries == null || entries.isMissingNode() || entries.isNull()) && totalRecords == 0) {
            return new CommvaultBackupJobsResponse(0, List.of());
        }
        if (entries == null || !entries.isArray()) {
            throw new IllegalStateException("Commvault Job API returned an unexpected response.");
        }
        List<CommvaultBackupJobResponse> jobs = new ArrayList<>();
        for (JsonNode entry : entries) {
            JsonNode summary = entry.path("jobSummary");
            String type = summary.path("jobType").asText("");
            if (!isBackupJob(type)) continue;
            String returnedClientId = summary.path("subclient").path("clientId").asText("").trim();
            // The provider query is scoped by clientId; never expose a row for another client.
            if (!clientId.equals(returnedClientId)) continue;
            String jobId = summary.path("jobId").asText("").trim();
            if (jobId.isEmpty() || !jobId.matches("[1-9][0-9]*")) {
                throw new IllegalStateException("Commvault Job API returned a backup job without a valid ID.");
            }
            jobs.add(new CommvaultBackupJobResponse(jobId, clientId,
                    summary.path("subclient").path("subclientId").asText(""),
                    summary.path("subclientName").asText(""), summary.path("status").asText("Unknown"),
                    summary.path("backupLevelName").asText(summary.path("backupLevel").asText("")),
                    epochSeconds(summary.path("jobStartTime")), optionalLong(summary.path("jobElapsedTime")),
                    optionalDouble(summary.path("percentComplete")), optionalLong(summary.path("sizeOfApplication")),
                    optionalLong(summary.path("sizeOfMediaOnDisk")), optionalLong(summary.path("totalFailedFiles"))));
        }
        return new CommvaultBackupJobsResponse(totalRecords >= 0 ? totalRecords : entries.size(),
                List.copyOf(jobs));
    }

    /** Read-only discovery for the first page of Commvault Console Alerts (Live Feeds). */
    public CommvaultConsoleAlertsResponse listConsoleAlerts(UUID connectionId) {
        return listConsoleAlerts(connectionId, DEFAULT_CONSOLE_ALERT_LIMIT);
    }

    /**
     * Read-only discovery for Commvault Console Alerts (Live Feeds) with safe record count limiting.
     * Note: Commvault status (e.g. 8 for unread, 4 for read) indicates whether the alert
     * was viewed within the Commvault Console and is NOT equivalent to MSP Portal's acknowledged/resolved status.
     */
    public CommvaultConsoleAlertsResponse listConsoleAlerts(UUID connectionId, int limit) {
        int effectiveLimit = limit <= 0 ? DEFAULT_CONSOLE_ALERT_LIMIT : Math.min(limit, MAX_CONSOLE_ALERT_LIMIT);
        JsonNode response = get(connectionId, "/Alert");
        if (response == null || !response.isObject()) {
            throw new IllegalStateException("Commvault Alert API returned an unexpected response.");
        }
        int totalAlerts = response.path("totalNoOfAlerts").asInt(0);
        int newAlerts = response.path("numberOfNewAlert").asInt(0);
        JsonNode feeds = response.path("feedsList");

        if (feeds == null || feeds.isMissingNode() || feeds.isNull()) {
            if (totalAlerts == 0) {
                return new CommvaultConsoleAlertsResponse(0, 0, List.of());
            }
            throw new IllegalStateException("Commvault Alert API returned an unexpected response.");
        }
        if (!feeds.isArray()) {
            throw new IllegalStateException("Commvault Alert API returned a non-array feedsList.");
        }

        List<CommvaultConsoleAlertItem> list = new ArrayList<>();
        for (JsonNode feed : feeds) {
            if (list.size() >= effectiveLimit) {
                break;
            }
            CommvaultConsoleAlertItem item = parseConsoleAlertItem(feed);
            if (item != null) {
                list.add(item);
            }
        }

        return new CommvaultConsoleAlertsResponse(totalAlerts, newAlerts, List.copyOf(list));
    }

    /**
     * Dedicated method for synchronization: fetches complete snapshot of Commvault Console Alerts
     * without limiting by UI page size.
     */
    public CommvaultAlertsSnapshot fetchAlertsSnapshotForSync(UUID connectionId) {
        JsonNode response = get(connectionId, "/Alert");
        if (response == null || !response.isObject()) {
            throw new IllegalStateException("Commvault Alert API returned an unexpected response.");
        }
        int totalAlerts = response.path("totalNoOfAlerts").asInt(0);
        int newAlerts = response.path("numberOfNewAlert").asInt(0);
        JsonNode feeds = response.path("feedsList");

        if (feeds == null || feeds.isMissingNode() || feeds.isNull()) {
            if (totalAlerts == 0) {
                return new CommvaultAlertsSnapshot(0, 0, List.of());
            }
            throw new IllegalStateException("Commvault Alert API returned an unexpected response.");
        }
        if (!feeds.isArray()) {
            throw new IllegalStateException("Commvault Alert API returned a non-array feedsList.");
        }

        List<CommvaultConsoleAlertItem> list = new ArrayList<>();
        for (JsonNode feed : feeds) {
            CommvaultConsoleAlertItem item = parseConsoleAlertItem(feed);
            if (item != null) {
                list.add(item);
            }
        }

        return new CommvaultAlertsSnapshot(totalAlerts, newAlerts, List.copyOf(list));
    }

    private static CommvaultConsoleAlertItem parseConsoleAlertItem(JsonNode feed) {
        String liveFeedId = feed.path("liveFeedId").asText(null);
        if (liveFeedId != null && liveFeedId.isBlank()) {
            liveFeedId = null;
        }
        String alertName = feed.path("alertName").asText(null);
        String alertType = feed.path("alertType").asText(null);
        String alertCriteria = feed.hasNonNull("alertcriteria")
                ? feed.path("alertcriteria").asText()
                : feed.path("alertCriteria").asText(null);
        Integer severity = feed.hasNonNull("severity") ? feed.path("severity").asInt() : null;
        Integer status = feed.hasNonNull("status") ? feed.path("status").asInt() : null;

        Long jobId = optionalLong(feed.path("jobId"));
        if (jobId != null && jobId <= 0) {
            jobId = null;
        }

        JsonNode clientNode = feed.path("client");
        if (clientNode.isMissingNode() && feed.has("clientEntity")) {
            clientNode = feed.path("clientEntity");
        }
        String clientId = null;
        String clientName = null;
        String clientDisplayName = null;
        if (!clientNode.isMissingNode() && !clientNode.isNull()) {
            String rawClientId = clientNode.path("clientId").asText(null);
            if (rawClientId != null && !rawClientId.isBlank() && !"0".equals(rawClientId)) {
                clientId = rawClientId.trim();
            }
            String rawClientName = clientNode.path("clientName").asText(null);
            if (rawClientName != null && !rawClientName.isBlank()) {
                clientName = rawClientName.trim();
            }
            String rawDisplayName = clientNode.path("displayName").asText(null);
            if (rawDisplayName != null && !rawDisplayName.isBlank()) {
                clientDisplayName = rawDisplayName.trim();
            }
        }

        Instant detectedTime = null;
        String timeValue = null;
        JsonNode detectedNode = feed.path("detectedTime");
        if (!detectedNode.isMissingNode() && !detectedNode.isNull()) {
            if (detectedNode.isObject()) {
                detectedTime = epochSeconds(detectedNode.path("time"));
                timeValue = detectedNode.path("timeValue").asText(null);
            } else if (detectedNode.isNumber()) {
                detectedTime = epochSeconds(detectedNode);
            }
        }

        Integer escalationLevel = feed.hasNonNull("escalationLevel") ? feed.path("escalationLevel").asInt() : null;
        Long notificationId = optionalLong(feed.path("ntNotificationId"));

        return new CommvaultConsoleAlertItem(
                liveFeedId,
                alertName,
                alertType,
                alertCriteria,
                severity,
                status,
                jobId,
                clientId,
                clientName,
                clientDisplayName,
                detectedTime,
                timeValue,
                escalationLevel,
                notificationId
        );
    }

    /**
     * Paginates through all backup executions within the 7-day window for a client.
     * Advances pagination offset based on raw API entries count before filtering by jobType.
     * Enforces safety limits: max 50 pages per client and active DB lease validity before each page request.
     * If safety limit is reached with more records remaining, or if abnormal response is encountered, throws IllegalStateException.
     */
    public CommvaultBackupJobsResponse listAllBackupJobs(UUID connectionId, String clientId, CommvaultSyncLock.Lease lease) {
        return listAllBackupJobs(connectionId, clientId, DEFAULT_MAX_PAGES_PER_CLIENT, DEFAULT_JOB_PAGE_SIZE, lease);
    }

    public CommvaultBackupJobsResponse listAllBackupJobs(UUID connectionId, String clientId,
                                                         int maxPages, int pageSize,
                                                         CommvaultSyncLock.Lease lease) {
        if (clientId == null || !clientId.matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("Commvault client ID must be a positive number.");
        }
        if (maxPages <= 0) {
            throw new IllegalArgumentException("maxPages must be greater than 0");
        }
        if (pageSize <= 0) {
            throw new IllegalArgumentException("pageSize must be greater than 0");
        }

        Map<String, CommvaultBackupJobResponse> allJobs = new LinkedHashMap<>();
        Set<String> seenRawJobIds = new HashSet<>();
        int offset = 0;
        int pageCount = 0;
        int initialTotalRecords = -1;
        int reportedTotalRecords = -1;

        while (pageCount < maxPages) {
            if (lease != null) lease.ensureValid();

            String query = String.format("/Job?clientId=%s&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=%d&offset=%d",
                    clientId, pageSize, offset);
            JsonNode response = get(connectionId, query);
            pageCount++;

            int currentPageTotal = response == null ? -1 : response.path("totalRecordsWithoutPaging").asInt(-1);
            if (currentPageTotal >= 0) {
                if (initialTotalRecords == -1) {
                    initialTotalRecords = currentPageTotal;
                    reportedTotalRecords = currentPageTotal;
                } else if (currentPageTotal != initialTotalRecords) {
                    throw new IllegalStateException(String.format(
                            "Commvault job sync incomplete: client %s total records changed during pagination (was %d, now %d on page %d); unstable offset-based pagination aborted",
                            clientId, initialTotalRecords, currentPageTotal, pageCount));
                }
            }

            JsonNode entries = response == null ? null : response.path("jobs");

            // Empty or missing response checks
            if (entries == null || entries.isMissingNode() || entries.isNull()) {
                // Legitimate end of data if reported total is 0, or offset has reached or passed reported total
                if (reportedTotalRecords == 0 || (reportedTotalRecords >= 0 && offset >= reportedTotalRecords)) {
                    break;
                }
                throw new IllegalStateException(String.format(
                        "Commvault job sync incomplete: client %s expected %d total records but received missing jobs on page %d (offset=%d)",
                        clientId, reportedTotalRecords, pageCount, offset));
            }

            if (!entries.isArray()) {
                throw new IllegalStateException(String.format(
                        "Commvault Job API returned an unexpected non-array response on page %d (offset=%d)",
                        pageCount, offset));
            }

            // Raw entries count before filtering jobType
            int rawEntriesCount = entries.size();

            // Next page is empty
            if (rawEntriesCount == 0) {
                if (reportedTotalRecords == 0 || (reportedTotalRecords >= 0 && offset >= reportedTotalRecords)) {
                    break;
                }
                if (reportedTotalRecords > 0) {
                    throw new IllegalStateException(String.format(
                            "Commvault job sync incomplete: client %s expected %d total records but received empty page on page %d (offset=%d)",
                            clientId, reportedTotalRecords, pageCount, offset));
                }
                break;
            }

            // Abnormal page size check
            if (rawEntriesCount > pageSize) {
                throw new IllegalStateException(String.format(
                        "Commvault Job API returned abnormal page size for client %s: requested %d but received %d",
                        clientId, pageSize, rawEntriesCount));
            }

            for (JsonNode entry : entries) {
                JsonNode summary = entry.path("jobSummary");
                String rawJobId = summary.path("jobId").asText("").trim();
                if (!rawJobId.isEmpty()) {
                    if (!seenRawJobIds.add(rawJobId)) {
                        throw new IllegalStateException(String.format(
                                "Commvault job sync incomplete: client %s detected duplicate raw job ID %s across pages on page %d (offset-based shift); unstable pagination aborted",
                                clientId, rawJobId, pageCount));
                    }
                }

                String type = summary.path("jobType").asText("");
                if (!isBackupJob(type)) continue;

                String returnedClientId = summary.path("subclient").path("clientId").asText("").trim();
                // Scoped by clientId: never expose a row for another client
                if (!clientId.equals(returnedClientId)) continue;

                String jobId = rawJobId;
                if (!jobId.matches("[1-9][0-9]*")) {
                    throw new IllegalStateException("Commvault Job API returned a backup job without a valid ID.");
                }

                allJobs.put(jobId, new CommvaultBackupJobResponse(jobId, clientId,
                        summary.path("subclient").path("subclientId").asText(""),
                        summary.path("subclientName").asText(""), summary.path("status").asText("Unknown"),
                        summary.path("backupLevelName").asText(summary.path("backupLevel").asText("")),
                        epochSeconds(summary.path("jobStartTime")), optionalLong(summary.path("jobElapsedTime")),
                        optionalDouble(summary.path("percentComplete")), optionalLong(summary.path("sizeOfApplication")),
                        optionalLong(summary.path("sizeOfMediaOnDisk")), optionalLong(summary.path("totalFailedFiles"))));
            }

            // Advance offset by rawEntriesCount before filtering
            offset += rawEntriesCount;

            // Stop if offset reached or passed reported total records
            if (reportedTotalRecords >= 0 && offset >= reportedTotalRecords) {
                break;
            }

            // Short page check: fewer records returned than requested pageSize
            if (rawEntriesCount < pageSize) {
                if (reportedTotalRecords >= 0 && offset < reportedTotalRecords) {
                    throw new IllegalStateException(String.format(
                            "Commvault job sync incomplete: client %s expected %d total records but received short page of %d items (offset=%d)",
                            clientId, reportedTotalRecords, rawEntriesCount, offset));
                }
                break;
            }
        }

        // Safety limit check: reached maxPages while more records exist on provider
        if (pageCount >= maxPages) {
            boolean hasMore = (reportedTotalRecords > 0 && offset < reportedTotalRecords);
            if (hasMore) {
                throw new IllegalStateException(String.format(
                        "Commvault job sync incomplete: client %s reached safety limit of %d pages (%d/%d records fetched)",
                        clientId, maxPages, offset, reportedTotalRecords));
            }
        }

        int finalTotal = reportedTotalRecords >= 0 ? Math.max(reportedTotalRecords, allJobs.size()) : allJobs.size();
        return new CommvaultBackupJobsResponse(finalTotal, List.copyOf(allJobs.values()));
    }

    private static Instant epochSeconds(JsonNode value) {
        Long seconds = optionalLong(value);
        return seconds == null || seconds <= 0 ? null : Instant.ofEpochSecond(seconds);
    }

    private static Long optionalLong(JsonNode value) {
        if (value == null || value.isMissingNode() || value.isNull()) return null;
        return value.canConvertToLong() ? value.asLong() : null;
    }

    private static Double optionalDouble(JsonNode value) {
        if (value == null || value.isMissingNode() || value.isNull()) return null;
        double number = value.asDouble(Double.NaN);
        return Double.isFinite(number) ? number : null;
    }

    /** Read-only request with one re-login after a rejected session. */
    public JsonNode get(UUID connectionId, String path) {
        if (!path.startsWith("/") || path.startsWith("//")) throw new IllegalArgumentException("Invalid Commvault API path.");
        ProviderConnection connection = connection(connectionId);
        String url = apiRoot(connection.getBaseUrl()) + path;
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpHeaders headers = jsonHeaders();
            headers.set("Authtoken", getOrAuthenticateToken(connectionId));
            try {
                return withHttp(connection, http ->
                        http.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class).getBody());
            } catch (HttpStatusCodeException e) {
                if (e.getStatusCode().value() == 401 && attempt == 0) {
                    invalidateToken(connectionId);
                    continue;
                }
                throw new IllegalStateException("Commvault " + path + " failed with HTTP " + e.getStatusCode().value() + ".", e);
            } catch (ResourceAccessException e) {
                throw connectionFailure(path, e);
            }
        }
        throw new IllegalStateException("Commvault rejected the refreshed token.");
    }

    public void invalidateToken(UUID connectionId) { tokenCache.remove(connectionId); }

    private static IllegalStateException connectionFailure(String operation, ResourceAccessException error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLException) {
                return new IllegalStateException("Commvault " + operation + " failed TLS verification. Check the certificate, hostname and Java truststore.", error);
            }
            if (cause instanceof UnknownHostException) {
                return new IllegalStateException("Commvault hostname cannot be resolved by the backend machine.", error);
            }
        }
        return new IllegalStateException("Cannot reach Commvault " + operation + " (network or timeout).", error);
    }

    private ProviderConnection connection(UUID connectionId) {
        return connectionRepository.findById(connectionId)
                .orElseThrow(() -> new IllegalArgumentException("Commvault connection not found."));
    }

    private record Credentials(String username, String password, String domain) {}

    private Credentials credentials(UUID connectionId) {
        ProviderCredential stored = credentialManager.getCredential(connectionId)
                .orElseThrow(() -> new IllegalStateException("Commvault credentials are missing."));
        String secret = stored.getSecretValue();
        if (secret == null || secret.isBlank()) throw new IllegalStateException("Commvault credentials are empty.");
        String username;
        String password;
        String domain = null;
        if (secret.stripLeading().startsWith("{")) {
            try {
                JsonNode node = mapper.readTree(secret);
                username = node.path("username").asText(null);
                password = node.path("password").asText(null);
                domain = node.path("domain").asText(null);
            } catch (Exception e) {
                throw new IllegalStateException("Commvault credentials must be valid JSON.", e);
            }
        } else {
            int separator = secret.indexOf(':');
            if (separator < 0) throw new IllegalStateException("Commvault credentials must contain a username and password.");
            username = secret.substring(0, separator);
            password = secret.substring(separator + 1);
        }
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new IllegalStateException("Commvault username and password are required.");
        }
        return new Credentials(username, password, domain == null || domain.isBlank() ? null : domain);
    }

    static String apiRoot(String configuredUrl) {
        if (configuredUrl == null || configuredUrl.isBlank()) throw new IllegalArgumentException("Commvault base URL is missing.");
        URI uri;
        try { uri = URI.create(configuredUrl.trim()); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("Commvault base URL is invalid.", e); }
        if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Commvault base URL must be an HTTP(S) host or API root without credentials or query.");
        }
        String root = configuredUrl.trim().replaceAll("/+$", "");
        String path = uri.getPath().replaceAll("/+$", "");
        if (path.isEmpty()) return root + "/commandcenter/api";
        if (path.equalsIgnoreCase("/commandcenter") || path.equalsIgnoreCase("/webconsole")) return root + "/api";
        if (path.equalsIgnoreCase("/commandcenter/api") || path.equalsIgnoreCase("/webconsole/api")) return root;
        throw new IllegalArgumentException("Commvault base URL must end at /commandcenter or /commandcenter/api (or the webconsole equivalent).");
    }

    private static HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }
}
