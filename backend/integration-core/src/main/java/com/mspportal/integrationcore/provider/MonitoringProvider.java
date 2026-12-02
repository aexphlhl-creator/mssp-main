package com.mspportal.integrationcore.provider;

import com.mspportal.common.exception.ApiException;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongConsumer;
import com.mspportal.integrationcore.dto.DiscoveredResource;
import com.mspportal.integrationcore.dto.MetricHistory;
import com.mspportal.integrationcore.dto.NormalizedAlert;
import com.mspportal.integrationcore.dto.NormalizedMetric;
import com.mspportal.integrationcore.enums.ProviderCapability;

/**
 * Core abstraction for all monitoring provider implementations.
 *
 * <p>Each implementation must:
 * <ul>
 *   <li>Return a stable, uppercase identifier from {@link #getProviderName()}.
 *   <li>Declare its supported capabilities via {@link #supportedCapabilities()}.
 *   <li>Contain ALL provider-specific logic internally (API keys, metric key mapping, severity
 *       mapping, auth, etc.). Generic services must never reference provider-specific classes.
 * </ul>
 *
 * <p>The {@link MonitoringProviderRegistry} auto-discovers all {@code @Component} implementations
 * at startup. Adding a new provider requires only: implement this interface + {@code @Component}.
 * Zero changes to generic services are required.
 */
public interface MonitoringProvider {

    /**
     * Returns the stable, uppercase provider identifier used by the registry.
     * Examples: "ZABBIX", "MOTADATA", "PROMETHEUS"
     * This value must NOT change between deployments — it is used as the registry key
     * and stored in {@code ProviderConnection.providerName}.
     */
    String getProviderName();

    /**
     * Returns the set of {@link ProviderCapability} values this provider actually supports.
     * Generic services and the frontend derive their capability lists from this declaration.
     * Providers must NOT return capabilities they do not implement.
     */
    default Set<ProviderCapability> supportedCapabilities() {
        return Collections.emptySet();
    }

    boolean testConnection();

    default boolean testConnection(UUID connectionId) {
        return testConnection();
    }

    List<Object> getSites();
    List<Object> getDevices();
    List<Object> getMetrics();
    List<Object> getAlerts();
    Object getSummary();

    default String executeAction(String actionType, String targetEntityId) {
        return "UNSUPPORTED";
    }

    default List<DiscoveredResource> discoverSites() {
        throw ApiException.badRequest("Discovery of sites is not supported by this provider");
    }

    default List<DiscoveredResource> discoverSites(UUID connectionId) {
        return discoverSites();
    }

    default List<DiscoveredResource> discoverDevices() {
        throw ApiException.badRequest("Discovery of devices is not supported by this provider");
    }

    default List<DiscoveredResource> discoverDevices(UUID connectionId) {
        return discoverDevices();
    }

    /** As above, with provider calls cut at the deadline of the host step (docs/THIET_KE_METRIC_1_PHUT.md §8). */
    default List<DiscoveredResource> discoverDevices(UUID connectionId, Instant deadline) {
        return discoverDevices(connectionId);
    }

    default List<DiscoveredResource> discoverAlerts() {
        throw ApiException.badRequest("Discovery of alerts is not supported by this provider");
    }

    default List<DiscoveredResource> discoverAlerts(UUID connectionId) {
        return discoverAlerts();
    }

    /**
     * Returns live normalized metrics for the given device external resource ID.
     * All provider-specific metric key interpretation must happen inside this method.
     * Generic services receive only {@link NormalizedMetric} values with generic names
     * ("CPU", "Memory", "Disk").
     */
    default List<NormalizedMetric> getMetrics(UUID connectionId, String externalResourceId) {
        return Collections.emptyList();
    }

    /**
     * Returns live normalized alerts for the given device external resource ID.
     * All provider-specific severity mapping, status interpretation, and alert normalization
     * must happen inside this method.
     */
    default List<NormalizedAlert> getAlerts(UUID connectionId, String externalResourceId) {
        return Collections.emptyList();
    }

    /** Metrics of many resources keyed by external ID. Override when the provider can fetch them in one call. */
    default Map<String, List<NormalizedMetric>> getMetricsBatch(UUID connectionId, Collection<String> externalResourceIds) {
        Map<String, List<NormalizedMetric>> result = new HashMap<>();
        externalResourceIds.forEach(id -> result.put(id, getMetrics(connectionId, id)));
        return result;
    }

    /** As above, with provider calls cut at the deadline of the step (docs/THIET_KE_METRIC_1_PHUT.md §8). */
    default Map<String, List<NormalizedMetric>> getMetricsBatch(UUID connectionId, Collection<String> externalResourceIds, Instant deadline) {
        return getMetricsBatch(connectionId, externalResourceIds);
    }

    /**
     * Per-minute snapshots for [from, to) built from the provider's history (docs/THIET_KE_METRIC_1_PHUT.md §3).
     * Provider calls stop at the deadline; a range too large for one slice throws MetricHistoryTooLargeException.
     * Every history row read is reported to {@code rowsRead} as it arrives, also for reads that end in an error (§8).
     * Providers without history return nothing.
     */
    default MetricHistory getMetricHistory(UUID connectionId, Collection<String> externalResourceIds,
                                           Instant from, Instant to, Instant deadline, LongConsumer rowsRead) {
        return MetricHistory.EMPTY;
    }

    /**
     * A fingerprint of each resource's metric item set, to notice a changed item set while a device backs off (§7).
     * Resources without items are left out; providers that cannot tell return nothing.
     */
    default Map<String, Long> getMetricItemFingerprints(UUID connectionId, Collection<String> externalResourceIds, Instant deadline) {
        return Map.of();
    }

    /** Alerts (open and recently resolved) of many resources keyed by external ID. Override for a batched call. */
    default Map<String, List<NormalizedAlert>> getAlertsBatch(UUID connectionId, Collection<String> externalResourceIds) {
        Map<String, List<NormalizedAlert>> result = new HashMap<>();
        externalResourceIds.forEach(id -> result.put(id, getAlerts(connectionId, id)));
        return result;
    }

    /** As above, with provider calls cut at the deadline of the alert step (docs/THIET_KE_METRIC_1_PHUT.md §8). */
    default Map<String, List<NormalizedAlert>> getAlertsBatch(UUID connectionId, Collection<String> externalResourceIds, Instant deadline) {
        return getAlertsBatch(connectionId, externalResourceIds);
    }

    /**
     * Returns native provider data for the given device and capability.
     * The returned ProviderDataResponse data must be strictly sanitized and free of secrets.
     */
    default com.mspportal.integrationcore.dto.ProviderDataResponse getNativeProviderData(UUID connectionId, String externalResourceId, ProviderCapability capability) {
        throw ApiException.badRequest("This provider does not offer this data");
    }
}
