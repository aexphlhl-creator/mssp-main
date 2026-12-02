package com.mspportal.integrationcore.controller;

import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.dto.DiscoveredResource;
import com.mspportal.integrationcore.dto.ProviderConnectionRequest;
import com.mspportal.integrationcore.dto.ProviderConnectionResponse;
import com.mspportal.integrationcore.dto.ProviderConnectionSummary;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderCapability;
import com.mspportal.integrationcore.enums.ProviderResourceType;
import com.mspportal.integrationcore.enums.ProviderStatus;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import com.mspportal.integrationcore.repository.ProviderResourceMappingRepository;
import com.mspportal.integrationcore.credential.ProviderCredentialManager;
import com.mspportal.integrationcore.provider.MonitoringProviderRegistry;
import com.mspportal.integrationcore.service.HostGroupScopes;
import com.mspportal.integrationcore.service.ProviderDiscoveryService;
import com.mspportal.integrationcore.service.ProviderHealthService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/v1/providers")
public class ProviderConnectionController {

    private final ProviderHealthService providerHealthService;
    private final ProviderDiscoveryService providerDiscoveryService;
    private final ProviderConnectionRepository connectionRepository;
    private final ProviderCredentialManager credentialManager;
    private final ProviderResourceMappingRepository mappingRepository;
    private final MonitoringProviderRegistry monitoringProviders;
    private final TransactionTemplate transactions;
    private final List<com.mspportal.integrationcore.cleanup.ProviderDataReferences> references;
    private final com.mspportal.integrationcore.repository.ProviderSyncRunRepository syncRuns;
    private final HostGroupScopes hostGroupScopes;

    public ProviderConnectionController(ProviderHealthService providerHealthService,
                                        ProviderDiscoveryService providerDiscoveryService,
                                        ProviderConnectionRepository connectionRepository,
                                        ProviderCredentialManager credentialManager,
                                        ProviderResourceMappingRepository mappingRepository,
                                        MonitoringProviderRegistry monitoringProviders,
                                        PlatformTransactionManager transactionManager,
                                        List<com.mspportal.integrationcore.cleanup.ProviderDataReferences> references,
                                        com.mspportal.integrationcore.repository.ProviderSyncRunRepository syncRuns,
                                        HostGroupScopes hostGroupScopes) {
        this.providerHealthService = providerHealthService;
        this.providerDiscoveryService = providerDiscoveryService;
        this.connectionRepository = connectionRepository;
        this.credentialManager = credentialManager;
        this.mappingRepository = mappingRepository;
        this.monitoringProviders = monitoringProviders;
        this.transactions = new TransactionTemplate(transactionManager);
        this.references = references;
        this.syncRuns = syncRuns;
        this.hostGroupScopes = hostGroupScopes;
    }

    @GetMapping
    public ResponseEntity<List<?>> listConnections() {
        String currentTenant = TenantContext.getCurrentTenant();
        if (currentTenant == null) {
            throw new AccessDeniedException("No active tenant context");
        }

        List<ProviderConnection> list = connectionRepository.findAll();
        return ResponseEntity.ok(list.stream().map(this::mapForCaller).toList());
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> getConnection(@PathVariable UUID id) {
        ProviderConnection conn = getConnectionAndVerifyTenant(id);
        return ResponseEntity.ok(mapForCaller(conn));
    }

    /** MSP staff manage the connection; a customer only needs to recognise it, so it gets the summary. */
    private Object mapForCaller(ProviderConnection conn) {
        ProviderConnectionResponse full = mapToResponse(conn);
        return PlatformCaller.is() ? full : ProviderConnectionSummary.of(full);
    }

    @PostMapping
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    public ResponseEntity<ProviderConnectionResponse> createConnection(@RequestBody ProviderConnectionRequest request) {
        checkProvider(request);
        checkCredential(request.getAuthenticationType(), request.getCredentialSecret());
        boolean newSecret = hasSecret(request);
        ProviderConnection conn = new ProviderConnection();
        conn.setProviderType(request.getProviderType());
        conn.setProviderName(request.getProviderName());
        conn.setDisplayName(request.getDisplayName());
        conn.setBaseUrl(checkBaseUrl(request.getBaseUrl()));
        applyCommvaultTransport(conn, request);
        conn.setAuthenticationType(request.getAuthenticationType());
        conn.setEnabled(!Boolean.FALSE.equals(request.getEnabled()));
        conn.setStatus(ProviderStatus.NOT_CONFIGURED);
        
        Set<ProviderCapability> capabilities = capabilities(request);
        if (capabilities != null) {
            conn.setCapabilities(capabilities);
        }

        // a new connection reads the groups ticked for it, none until they are
        // shortcut: a monitoring provider without host groups would read no host; the only live one has them, upgrade with the next
        conn.setAllGroups(false);
        applyScope(conn, request);
        hostGroupScopes.onServer(null, conn.getBaseUrl()).refuse(conn.scopeGroups(), false);
        requireCredentialWhenOn(conn, newSecret);
        ProviderConnection saved = connectionRepository.save(conn);

        if (newSecret) {
            credentialManager.saveCredential(saved.getId(), request.getAuthenticationType(), request.getCredentialSecret());
            ProviderStatus status = providerHealthService.testConnection(saved.getId()).status();
            saved.setStatus(status);
            saved = connectionRepository.save(saved);
        }

        return ResponseEntity.status(HttpStatus.CREATED).body(mapToResponse(saved));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    public ResponseEntity<ProviderConnectionResponse> updateConnection(@PathVariable UUID id, @RequestBody ProviderConnectionRequest request) {
        checkProvider(request);
        checkCredential(request.getAuthenticationType(), request.getCredentialSecret());
        ProviderConnection conn = getConnectionAndVerifyTenant(id);
        String baseUrl = checkBaseUrl(request.getBaseUrl());
        boolean newSecret = hasSecret(request);
        String previousConnectIp = conn.getCommvaultConnectIp();
        String previousTrustedCert = conn.getCommvaultTrustedCertPem();
        String storedCredentialType = credentialManager.getCredentialType(id).orElse(null);
        // the stored secret was given for its type: another type needs a secret of its own (the edit form asks for one too)
        if (!newSecret && storedCredentialType != null && request.getAuthenticationType() != null
                && !storedCredentialType.equals(request.getAuthenticationType())) {
            throw ApiException.badRequest("Changing the authentication type needs a new credential.");
        }
        // the status Test Health gave is about the server and credential it tested: saving another one tests again
        boolean otherTarget = !java.util.Objects.equals(conn.getBaseUrl(), baseUrl)
                || !java.util.Objects.equals(conn.getAuthenticationType(), request.getAuthenticationType());
        // a save is checked for what its scope adds, so a clash saved earlier is undone one connection at a time;
        // under another URL the whole scope is new on that server
        boolean sameServer = java.util.Objects.equals(conn.getBaseUrl(), baseUrl);
        Set<String> groupsBefore = sameServer ? conn.scopeGroups() : Set.of();
        boolean everyGroupBefore = sameServer && conn.readsEveryGroup();
        conn.setProviderType(request.getProviderType());
        conn.setProviderName(request.getProviderName());
        conn.setDisplayName(request.getDisplayName());
        conn.setBaseUrl(baseUrl);
        applyCommvaultTransport(conn, request);
        otherTarget |= !java.util.Objects.equals(previousConnectIp, conn.getCommvaultConnectIp())
                || !java.util.Objects.equals(previousTrustedCert, conn.getCommvaultTrustedCertPem());
        conn.setAuthenticationType(request.getAuthenticationType());
        if (request.getEnabled() != null) {
            conn.setEnabled(request.getEnabled());
        }

        Set<ProviderCapability> capabilities = capabilities(request);
        if (capabilities != null) {
            conn.setCapabilities(capabilities);
        }

        applyScope(conn, request);
        Set<String> added = new HashSet<>(conn.scopeGroups());
        added.removeAll(groupsBefore);
        hostGroupScopes.onServer(id, baseUrl).refuse(added, conn.readsEveryGroup() && !everyGroupBefore);
        requireCredentialWhenOn(conn, newSecret || storedCredentialType != null);
        ProviderConnection saved = connectionRepository.save(conn);
        // a host out of scope stays monitored here until a host step finds it gone, and import refuses it to the connection it
        // went to until then: the next minute reads the hosts. shortcut: a host step in flight writes its time back, so that
        // change waits the 5 minutes, or Sync Now; upgrade if scopes change often enough to meet one
        if (!groupsBefore.equals(conn.scopeGroups()) || everyGroupBefore != conn.readsEveryGroup()) {
            connectionRepository.forgetHostStep(id);
        }

        if (newSecret) {
            credentialManager.saveCredential(saved.getId(), request.getAuthenticationType(), request.getCredentialSecret());
        }
        if (newSecret || otherTarget) {
            ProviderStatus status = providerHealthService.testConnection(saved.getId()).status();
            saved.setStatus(status);
            saved = connectionRepository.save(saved);
        }

        return ResponseEntity.ok(mapToResponse(saved));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    public ResponseEntity<?> deleteConnection(@PathVariable UUID id) {
        ProviderConnection conn = getConnectionAndVerifyTenant(id);
        // Its mappings would go with it (ON DELETE CASCADE), leaving the devices behind, never synced again
        // shortcut: a device imported between this check and the delete is left unlinked; take a lock if imports and deletes overlap
        long devices = mappingRepository.countExistingDevicesNative(id);
        if (devices > 0) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body("This connection still has " + devices + " imported device(s). Delete those devices first, then delete the connection.");
        }
        try {
            // One transaction: when the connection cannot go, its credential stays too. §16: the connection row first,
            // then the devices whose alerts and snapshots its foreign keys set NULL; a deadlock victim runs once more, anew
            com.mspportal.common.db.DeadlockRetry.once("Deleting connection " + id, () -> transactions.executeWithoutResult(tx -> {
                connectionRepository.lockForDeleteNative(id);
                references.forEach(r -> r.lockBeforeConnectionDelete(id));
                credentialManager.deleteCredential(id);
                connectionRepository.delete(conn);
                connectionRepository.flush();
            }));
        } catch (DataIntegrityViolationException e) {
            // Every reference is CASCADE or SET NULL since V44; this stays for a foreign key added later without ON DELETE
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body("Other records still point at this connection, so it cannot be deleted yet.");
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/test")
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    public ResponseEntity<Map<String, String>> testConnection(@PathVariable UUID id) {
        ProviderConnection conn = getConnectionAndVerifyTenant(id); // before any call goes out to the provider
        ProviderHealthService.Health health = providerHealthService.testConnection(id);
        conn.setStatus(health.status());
        connectionRepository.save(conn);
        Map<String, String> body = new java.util.HashMap<>(Map.of("status", health.status().name()));
        if (health.reason() != null) body.put("reason", health.reason());
        return ResponseEntity.ok(body);
    }

    /** What the other connections to this connection's server have in their scope: the edit form locks what a save refuses. */
    @GetMapping("/{id}/scope-taken")
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    public HostGroupScopes.ServerScopes scopeTaken(@PathVariable UUID id) {
        ProviderConnection conn = getConnectionAndVerifyTenant(id);
        return hostGroupScopes.onServer(id, conn.getBaseUrl());
    }

    @GetMapping("/{id}/discover/{resourceType}")
    @PreAuthorize("hasAnyRole('PLATFORM_ADMIN', 'PLATFORM_TECH')")
    public ResponseEntity<List<DiscoveredResource>> discoverResources(
            @PathVariable UUID id,
            @PathVariable ProviderResourceType resourceType) {
        List<DiscoveredResource> resources = providerDiscoveryService.discoverResources(id, resourceType).stream()
                .map(DiscoveredResource::forBrowser)
                .toList();
        return ResponseEntity.ok(resources);
    }

    private ProviderConnection getConnectionAndVerifyTenant(UUID id) {
        String currentTenant = TenantContext.getCurrentTenant();
        ProviderConnection conn = connectionRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("Connection not found"));
        if (currentTenant != null && !currentTenant.equals(conn.getTenantId())) {
            throw new AccessDeniedException("Unauthorized connection access");
        }
        return conn;
    }

    /** Every connection names its kind and its provider; without them the database refuses the row without saying why. */
    static void checkProvider(ProviderConnectionRequest request) {
        if (request.getProviderType() == null) {
            throw ApiException.badRequest("Invalid value for 'providerType'");
        }
        if (request.getProviderName() == null || request.getProviderName().isBlank()) {
            throw ApiException.badRequest("Invalid value for 'providerName'");
        }
    }

    private static boolean hasSecret(ProviderConnectionRequest request) {
        return request.getCredentialSecret() != null && !request.getCredentialSecret().isEmpty();
    }

    private static void applyCommvaultTransport(ProviderConnection conn, ProviderConnectionRequest request) {
        boolean commvault = conn.getProviderType() == com.mspportal.integrationcore.enums.ProviderType.BACKUP
                && "COMMVAULT".equalsIgnoreCase(conn.getProviderName());
        if (!commvault) {
            if ((request.getCommvaultConnectIp() != null && !request.getCommvaultConnectIp().isBlank())
                    || (request.getCommvaultTrustedCertPem() != null && !request.getCommvaultTrustedCertPem().isBlank())) {
                throw ApiException.badRequest("Commvault transport settings require a Commvault backup connection.");
            }
            conn.setCommvaultConnectIp(null);
            conn.setCommvaultTrustedCertPem(null);
            return;
        }
        if (request.getCommvaultConnectIp() != null) {
            conn.setCommvaultConnectIp(checkConnectIp(request.getCommvaultConnectIp()));
        }
        if (request.getCommvaultTrustedCertPem() != null) {
            conn.setCommvaultTrustedCertPem(checkTrustedCertPem(request.getCommvaultTrustedCertPem()));
        }
        if ((conn.getCommvaultConnectIp() != null || conn.getCommvaultTrustedCertPem() != null)
                && !"https".equalsIgnoreCase(URI.create(conn.getBaseUrl()).getScheme())) {
            throw ApiException.badRequest("Commvault private IP and custom certificate require an HTTPS URL.");
        }
    }

    static String checkConnectIp(String value) {
        String ip = value.trim();
        if (ip.isEmpty()) return null;
        boolean ipv4 = ip.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}");
        boolean ipv6 = ip.contains(":") && ip.matches("[0-9A-Fa-f:.]+");
        if (!ipv4 && !ipv6) throw ApiException.badRequest("Commvault connect address must be an IP address without a port.");
        try {
            InetAddress parsed = InetAddress.getByName(ip);
            if ((ipv4 && parsed.getAddress().length != 4) || (ipv6 && !(parsed instanceof Inet6Address))) {
                throw ApiException.badRequest("Invalid Commvault connect IP address.");
            }
        } catch (java.net.UnknownHostException e) {
            throw ApiException.badRequest("Invalid Commvault connect IP address.");
        }
        return ip;
    }

    static String checkTrustedCertPem(String value) {
        String pem = value.trim();
        if (pem.isEmpty()) return null;
        if (pem.length() > 65536 || !pem.contains("-----BEGIN CERTIFICATE-----") || pem.contains("PRIVATE KEY")) {
            throw ApiException.badRequest("Upload only PEM certificates (maximum 64 KB), without a private key.");
        }
        try {
            var certificates = CertificateFactory.getInstance("X.509")
                    .generateCertificates(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
            if (certificates.isEmpty()) throw ApiException.badRequest("No X.509 certificate found in PEM file.");
            for (var certificate : certificates) ((X509Certificate) certificate).checkValidity();
        } catch (java.security.cert.CertificateException e) {
            throw ApiException.badRequest("Invalid or expired Commvault PEM certificate.");
        }
        return pem;
    }

    /**
     * A monitoring connection that is on is run every minute, and without a credential every run fails: until it has one,
     * it waits switched off. Other kinds are not synced here.
     */
    private static void requireCredentialWhenOn(ProviderConnection conn, boolean hasCredential) {
        if (conn.getProviderType() == com.mspportal.integrationcore.enums.ProviderType.MONITORING && conn.isEnabled() && !hasCredential) {
            throw ApiException.badRequest("A monitoring connection needs a credential before it is enabled. "
                    + "Add the credential, or save it disabled.");
        }
    }

    /**
     * A credential sent with a create or update. null or "" means "keep the stored one" (the edit form sends nothing when
     * the secret field is left empty); anything else must be usable, or the save is refused before anything is stored.
     * The reasons never quote the secret.
     */
    static void checkCredential(String authenticationType, String secret) {
        if (secret == null || secret.isEmpty()) {
            return;
        }
        if (secret.isBlank()) {
            throw ApiException.badRequest("The credential is blank. Leave the field empty to keep the stored credential.");
        }
        if (!"USERNAME_PASSWORD".equals(authenticationType)) {
            return;
        }
        String value = secret.trim();
        boolean complete;
        if (value.startsWith("{")) {
            try {
                com.fasterxml.jackson.databind.JsonNode json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(value);
                complete = !json.path("username").asText("").isBlank() && !json.path("password").asText("").isBlank();
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                complete = false; // the parser message can quote the secret
            }
        } else {
            int colon = value.indexOf(':'); // "user:password", as the form sends it
            complete = colon > 0 && colon < value.length() - 1;
        }
        if (!complete) {
            throw ApiException.badRequest("The credential needs both a user name and a password.");
        }
    }

    /**
     * The URL the provider clients append their API path to: http or https, a host, no user name, password, query or
     * fragment. Throws with the reason, which GlobalExceptionHandler answers as 400; returns the trimmed URL.
     */
    static String checkBaseUrl(String baseUrl) {
        String url = baseUrl == null ? "" : baseUrl.trim();
        if (url.isEmpty()) {
            throw ApiException.badRequest("Base URL is required.");
        }
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw ApiException.badRequest("Base URL is not a valid URL: " + e.getReason() + ".");
        }
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw ApiException.badRequest("Base URL must start with http:// or https://.");
        }
        if (uri.getRawUserInfo() != null) { // the URL is shown on screen; the credential has its own field
            throw ApiException.badRequest("Base URL must not contain a user name or password. Enter them as the credential.");
        }
        if (uri.getHost() == null) {
            throw ApiException.badRequest("Base URL must include a host name, such as https://zabbix.example.com.");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) { // the clients append their API path at the end
            throw ApiException.badRequest("Base URL must not contain ? or #.");
        }
        return url;
    }

    /**
     * A registered monitoring provider declares its capabilities in code (supportedCapabilities): those are stored and
     * the client's list is ignored. Other providers are not in the registry yet and keep the list sent.
     */
    private Set<ProviderCapability> capabilities(ProviderConnectionRequest request) {
        return monitoringProviders.resolve(request.getProviderName())
                .<Set<ProviderCapability>>map(provider -> new HashSet<>(provider.supportedCapabilities()))
                .orElseGet(() -> request.getCapabilities() == null ? null : request.getCapabilities().stream()
                        .map(ProviderCapability::valueOf)
                        .collect(Collectors.toSet()));
    }

    /**
     * The ticked groups are the scope, none ticked reads no host. Left out (the group list could not be read), the scope stays
     * as it is, a connection saved to read every group before included.
     */
    private static void applyScope(ProviderConnection conn, ProviderConnectionRequest request) {
        if (request.getScopeGroupIds() != null) {
            conn.setScopeGroupIds(joinScope(request.getScopeGroupIds()));
            conn.setAllGroups(false);
        }
    }

    private static String joinScope(List<String> groupIds) {
        return groupIds.stream().map(String::trim).filter(id -> !id.isEmpty()).collect(Collectors.joining(","));
    }

    private ProviderConnectionResponse mapToResponse(ProviderConnection conn) {
        ProviderConnectionResponse resp = new ProviderConnectionResponse();
        resp.setId(conn.getId());
        resp.setTenantId(conn.getTenantId());
        resp.setProviderType(conn.getProviderType());
        resp.setProviderName(conn.getProviderName());
        resp.setDisplayName(conn.getDisplayName());
        resp.setBaseUrl(conn.getBaseUrl());
        resp.setCommvaultConnectIp(conn.getCommvaultConnectIp());
        resp.setCommvaultTrustedCertConfigured(conn.getCommvaultTrustedCertPem() != null);
        resp.setAuthenticationType(conn.getAuthenticationType());
        resp.setStatus(conn.getStatus());
        resp.setEnabled(conn.isEnabled());
        resp.setLastSyncAt(conn.getLastSyncAt());
        // a connection without any run yet counts from its creation: its first minute may simply not have come
        java.time.Instant lastRun = conn.getLastSyncAt() != null ? conn.getLastSyncAt() : conn.getCreatedAt();
        resp.setSyncOverdue(conn.isEnabled() && conn.getProviderType() == com.mspportal.integrationcore.enums.ProviderType.MONITORING
                && (lastRun == null || lastRun.isBefore(java.time.Instant.now().minus(ProviderConnection.SYNC_OVERDUE_AFTER))));
        resp.setLastSuccessfulSyncAt(conn.getLastSuccessfulSyncAt());
        resp.setLastError(conn.getLastError());
        syncRuns.findFailures(conn.getId(), org.springframework.data.domain.PageRequest.of(0, 1)).stream().findFirst()
                .ifPresent(run -> resp.setLastFailure(new ProviderConnectionResponse.LastFailure(
                        run.getCompletedAt() != null ? run.getCompletedAt() : run.getStartedAt(), run.getStatus(), run.getErrorMessage())));
        resp.setProviderVersion(conn.getProviderVersion());
        resp.setScopeGroupIds(conn.getScopeGroupIds() == null || conn.getScopeGroupIds().isBlank()
                ? List.of() : List.of(conn.getScopeGroupIds().split(",")));
        resp.setAllGroups(conn.readsEveryGroup());
        resp.setCreatedAt(conn.getCreatedAt());
        resp.setCredentialConfigured(credentialManager.getCredentialType(conn.getId()).isPresent());
        
        if (conn.getCapabilities() != null) {
            resp.setCapabilities(conn.getCapabilities().stream()
                    .map(ProviderCapability::name)
                    .collect(Collectors.toList()));
        }
        
        return resp;
    }
}
