package com.mspportal.integrationcore.sync;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.integrationcore.entity.ProviderRawData;
import com.mspportal.integrationcore.entity.ProviderSyncRun;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderRawDataRepository;
import com.mspportal.integrationcore.repository.ProviderSyncRunRepository;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;

@Service
public abstract class BaseProviderSyncService {

    protected final ProviderSyncRunRepository syncRunRepository;
    protected final ProviderRawDataRepository rawDataRepository;
    protected final ObjectMapper objectMapper;

    protected BaseProviderSyncService(ProviderSyncRunRepository syncRunRepository,
                                      ProviderRawDataRepository rawDataRepository,
                                      ObjectMapper objectMapper) {
        this.syncRunRepository = syncRunRepository;
        this.rawDataRepository = rawDataRepository;
        this.objectMapper = objectMapper;
    }

    protected ProviderSyncRun startSync(ProviderConnection connection) {
        ProviderSyncRun run = new ProviderSyncRun();
        run.setProviderConnection(connection);
        run.setTenantId(connection.getTenantId());
        run.setStartedAt(Instant.now());
        run.setStatus("RUNNING");
        run.setObjectsFetched(0);
        run.setObjectsCreated(0);
        run.setObjectsUpdated(0);
        run.setObjectsFailed(0);
        return syncRunRepository.save(run);
    }

    protected void completeSync(ProviderSyncRun run, String status, String message) {
        run.setCompletedAt(Instant.now());
        run.setStatus(status);
        run.setErrorMessage(message);
        syncRunRepository.save(run);
    }

    protected String calculateHash(String payload) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hexString = new StringBuilder(2 * hash.length);
            for (byte b : hash) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) {
                    hexString.append('0');
                }
                hexString.append(hex);
            }
            return hexString.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            return String.valueOf(payload.hashCode());
        }
    }

    protected void fetchWithPaginationPlaceholder(ProviderConnection connection, ProviderSyncRun run, String endpoint) {
        boolean hasMore = true;
        int page = 0;
        int limit = 50; // default pagination limit
        int maxRetries = 3;
        int timeoutMs = 15000;
        
        while (hasMore) {
            boolean success = false;
            int attempt = 0;
            
            while (!success && attempt < maxRetries) {
                try {
                    // Simulating a paginated API call with RestTemplate and Timeout
                    // String paginatedEndpoint = endpoint + "?offset=" + (page * limit) + "&limit=" + limit;
                    // RestTemplate restTemplate = new RestTemplate(getClientHttpRequestFactory(timeoutMs));
                    // ResponseEntity<List> response = restTemplate.getForEntity(paginatedEndpoint, List.class);
                    // List<Object> items = response.getBody();
                    
                    // Mock processing
                    int itemsFetched = limit; // Assume we fetched `limit` items
                    run.setObjectsFetched(run.getObjectsFetched() != null ? run.getObjectsFetched() + itemsFetched : itemsFetched);
                    
                    success = true;
                    // Mock condition for ending pagination
                    hasMore = page < 2; // stop after 3 pages for this placeholder
                } catch (Exception e) {
                    attempt++;
                    if (attempt >= maxRetries) {
                        completeSync(run, "FAILED", "Failed after " + maxRetries + " attempts: " + e.getMessage());
                        return;
                    }
                    try {
                        long backoff = (long) Math.pow(2, attempt) * 1000;
                        Thread.sleep(backoff);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
            page++;
        }
    }
    
    private org.springframework.http.client.ClientHttpRequestFactory getClientHttpRequestFactory(int timeoutMs) {
        org.springframework.http.client.SimpleClientHttpRequestFactory factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(timeoutMs);
        factory.setReadTimeout(timeoutMs);
        return factory;
    }

    /**
     * Stores the payload as raw evidence. An unchanged payload only refreshes the timestamps of its latest row,
     * so a sync every few minutes does not add one row per object per run. Returns the stored row, or null
     * when the payload could not be serialized.
     */
    protected ProviderRawData saveRawData(ProviderConnection connection, ProviderSyncRun run, String resourceType, String objectId, Object payloadObj, String endpoint) {
        String payloadStr;
        try {
            payloadStr = objectMapper.writeValueAsString(payloadObj);
        } catch (JsonProcessingException e) {
            run.setObjectsFailed(run.getObjectsFailed() != null ? run.getObjectsFailed() + 1 : 1);
            return null;
        }
        String hash = calculateHash(payloadStr);
        // Reuse any row with this payload, not only the latest: a host that goes A -> B -> A sends payload A again,
        // and inserting it twice breaks unq_provider_raw_data and with it every later sync of the connection.
        ProviderRawData rawData = rawDataRepository
                .findFirstByProviderConnectionIdAndResourceTypeAndProviderObjectIdAndPayloadHash(connection.getId(), resourceType, objectId, hash)
                .orElseGet(() -> {
                    ProviderRawData created = new ProviderRawData();
                    created.setProviderConnection(connection);
                    created.setTenantId(connection.getTenantId());
                    created.setProviderType(connection.getProviderType());
                    created.setProviderName(connection.getProviderName());
                    created.setResourceType(resourceType);
                    created.setProviderObjectId(objectId);
                    created.setEndpoint(endpoint);
                    created.setPayload(payloadStr);
                    created.setPayloadHash(hash);
                    return created;
                });
        Instant now = Instant.now();
        rawData.setCollectedAt(now); // also keeps an unchanged row clear of the 30-day cleanup
        rawData.setLastSeenAt(now);
        rawData.setLastSyncedAt(now);
        rawData.setSyncRunId(run.getId() != null ? run.getId().toString() : null);
        rawData.setIngestionStatus("PROCESSED");
        return rawDataRepository.save(rawData);
    }
}
