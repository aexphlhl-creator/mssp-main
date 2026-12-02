package com.mspportal.monitoring.service;

import com.mspportal.common.exception.ApiException;
import com.mspportal.monitoring.dto.DeviceMetricResponse;
import com.mspportal.monitoring.entity.DeviceMetric;
import com.mspportal.monitoring.repository.DeviceMetricRepository;
import com.mspportal.monitoring.repository.DeviceRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.DoubleSummaryStatistics;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;

@Service
public class MetricService {

    private final DeviceMetricRepository metricRepository;
    private final DeviceRepository deviceRepository;
    private final MonitoringServiceHelper helper;

    public MetricService(DeviceMetricRepository metricRepository,
                         DeviceRepository deviceRepository,
                         MonitoringServiceHelper helper) {
        this.metricRepository = metricRepository;
        this.deviceRepository = deviceRepository;
        this.helper = helper;
    }

    @Transactional(readOnly = true)
    public List<DeviceMetricResponse> getDeviceMetrics(UUID deviceId, String requestedTenantId) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            deviceRepository.findById(deviceId).orElseThrow(() -> ApiException.notFound("Device not found"));
            
            List<DeviceMetricResponse> list = metricRepository.findByDeviceIdOrderByCollectedAtDesc(deviceId, PageRequest.of(0, 50))
                    .getContent().stream().map(this::mapToResponse).collect(Collectors.toList());

            if (list.isEmpty()) {
                DeviceMetricResponse latest = getLatestMetric(deviceId, null);
                if (latest != null) {
                    return Collections.singletonList(latest);
                }
            }
            return list;
        });
    }

    @Transactional(readOnly = true)
    public List<DeviceMetricResponse> getDeviceMetricsSince(UUID deviceId, java.time.Instant since, String requestedTenantId) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            deviceRepository.findById(deviceId).orElseThrow(() -> ApiException.notFound("Device not found"));
            List<DeviceMetric> rows = metricRepository.findByDeviceIdAndCollectedAtAfterOrderByCollectedAtAsc(deviceId, since);
            return aggregate(rows, bucketFor(Duration.between(since, Instant.now())));
        });
    }

    /**
     * Chart resolution by range (docs/THIET_KE_METRIC_1_PHUT.md §2): 1h/6h per minute, 24h per 2 minutes, 7d per 15.
     * Cut-offs sit between the UI ranges because "since" is computed on the client, so a 6h request arrives a little over 6h.
     */
    static Duration bucketFor(Duration range) {
        if (range.compareTo(Duration.ofHours(12)) <= 0) return Duration.ofMinutes(1);
        if (range.compareTo(Duration.ofDays(3)) <= 0) return Duration.ofMinutes(2);
        return Duration.ofMinutes(15);
    }

    /**
     * One point per bucket that has snapshots, stamped with the bucket start: average as the value, plus min and max
     * so short peaks stay visible. Empty buckets are left out so charts still break at gaps; stored rows never change.
     */
    List<DeviceMetricResponse> aggregate(List<DeviceMetric> rows, Duration bucket) {
        long size = bucket.toMillis();
        Map<Long, List<DeviceMetric>> byBucket = new TreeMap<>();
        for (DeviceMetric m : rows) {
            byBucket.computeIfAbsent(Math.floorDiv(m.getCollectedAt().toEpochMilli(), size), k -> new ArrayList<>()).add(m);
        }
        List<DeviceMetricResponse> points = new ArrayList<>();
        byBucket.forEach((key, group) -> {
            DeviceMetricResponse r = mapToResponse(group.get(group.size() - 1)); // network, uptime and provenance of the last snapshot
            r.setCollectedAt(Instant.ofEpochMilli(key * size));
            DoubleSummaryStatistics cpu = stats(group, DeviceMetric::getCpuUsage);
            DoubleSummaryStatistics memory = stats(group, DeviceMetric::getMemoryUsage);
            DoubleSummaryStatistics disk = stats(group, DeviceMetric::getDiskUsage);
            r.setCpuUsage(avg(cpu)); r.setCpuMin(min(cpu)); r.setCpuMax(max(cpu));
            r.setMemoryUsage(avg(memory)); r.setMemoryMin(min(memory)); r.setMemoryMax(max(memory));
            r.setDiskUsage(avg(disk)); r.setDiskMin(min(disk)); r.setDiskMax(max(disk));
            points.add(r);
        });
        return points;
    }

    private static DoubleSummaryStatistics stats(List<DeviceMetric> group, Function<DeviceMetric, Double> field) {
        return group.stream().map(field).filter(Objects::nonNull).mapToDouble(Double::doubleValue).summaryStatistics();
    }

    private static Double avg(DoubleSummaryStatistics s) { return s.getCount() == 0 ? null : s.getAverage(); }
    private static Double min(DoubleSummaryStatistics s) { return s.getCount() == 0 ? null : s.getMin(); }
    private static Double max(DoubleSummaryStatistics s) { return s.getCount() == 0 ? null : s.getMax(); }

    @Transactional(readOnly = true)
    public DeviceMetricResponse getLatestMetric(UUID deviceId, String requestedTenantId) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            deviceRepository.findById(deviceId).orElseThrow(() -> ApiException.notFound("Device not found"));

            // Read from the database only; MonitoringSyncService keeps it current.
            return metricRepository.findFirstByDeviceIdOrderByCollectedAtDesc(deviceId)
                    .map(this::mapToResponse)
                    .orElse(null);
        });
    }

    public DeviceMetricResponse mapToResponse(DeviceMetric m) {
        DeviceMetricResponse r = new DeviceMetricResponse();
        r.setId(m.getId());
        r.setTenantId(m.getTenantId());
        r.setDeviceId(m.getDeviceId());
        r.setCollectedAt(m.getCollectedAt());
        r.setCpuUsage(m.getCpuUsage());
        r.setMemoryUsage(m.getMemoryUsage());
        r.setDiskUsage(m.getDiskUsage());
        r.setNetworkIn(m.getNetworkIn());
        r.setNetworkOut(m.getNetworkOut());
        r.setUptimeSeconds(m.getUptimeSeconds());
        r.setProviderConnectionId(m.getProviderConnectionId());
        r.setSyncRunId(m.getSyncRunId());
        return r;
    }
}
