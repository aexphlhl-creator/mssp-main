package com.mspportal.monitoring.service;

import com.mspportal.monitoring.dto.DeviceMetricResponse;
import com.mspportal.monitoring.entity.DeviceMetric;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MetricServiceTest {

    private final MetricService service = new MetricService(null, null, null);
    private static final Instant T0 = Instant.parse("2026-10-16T10:00:00Z");

    private static DeviceMetric snapshot(Instant at, Double cpu, Double memory) {
        DeviceMetric m = new DeviceMetric();
        m.setCollectedAt(at);
        m.setCpuUsage(cpu);
        m.setMemoryUsage(memory);
        return m;
    }

    @Test
    void bucketFollowsTheRangeShown() {
        assertEquals(Duration.ofMinutes(1), MetricService.bucketFor(Duration.ofHours(1)));
        assertEquals(Duration.ofMinutes(1), MetricService.bucketFor(Duration.ofHours(6)));
        assertEquals(Duration.ofMinutes(2), MetricService.bucketFor(Duration.ofHours(24)));
        assertEquals(Duration.ofMinutes(15), MetricService.bucketFor(Duration.ofDays(7)));
        // "since" is computed on the client, so the range arrives slightly longer than the option picked
        assertEquals(Duration.ofMinutes(1), MetricService.bucketFor(Duration.ofHours(6).plusSeconds(2)));
        assertEquals(Duration.ofMinutes(2), MetricService.bucketFor(Duration.ofHours(24).plusSeconds(2)));
    }

    @Test
    void shortPeakStaysVisibleThroughMax() {
        // 14 minutes at 20% and one minute at 100%: the average hides the peak, the max keeps it
        List<DeviceMetric> rows = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            rows.add(snapshot(T0.plus(Duration.ofMinutes(i)), i == 7 ? 100.0 : 20.0, 50.0));
        }

        List<DeviceMetricResponse> points = service.aggregate(rows, Duration.ofMinutes(15));

        assertEquals(1, points.size());
        DeviceMetricResponse p = points.get(0);
        assertEquals(T0, p.getCollectedAt());
        assertEquals(25.33, p.getCpuUsage(), 0.01);
        assertEquals(20.0, p.getCpuMin());
        assertEquals(100.0, p.getCpuMax());
        assertEquals(50.0, p.getMemoryUsage());
    }

    @Test
    void emptyBucketsAreLeftOutSoChartsStillBreak() {
        List<DeviceMetric> rows = List.of(
                snapshot(T0, 10.0, null),
                snapshot(T0.plus(Duration.ofMinutes(5)), 30.0, null)); // 10:02, 10:04 have nothing

        List<DeviceMetricResponse> points = service.aggregate(rows, Duration.ofMinutes(2));

        assertEquals(2, points.size());
        assertEquals(T0, points.get(0).getCollectedAt());
        assertEquals(T0.plus(Duration.ofMinutes(4)), points.get(1).getCollectedAt());
        assertNull(points.get(0).getMemoryUsage(), "a metric with no values in the bucket stays null");
    }

    @Test
    void singleSnapshotHasMinAndMaxEqualToItsValue() {
        List<DeviceMetricResponse> points = service.aggregate(
                List.of(snapshot(T0.plusSeconds(30), 42.0, null)), Duration.ofMinutes(1));

        assertEquals(42.0, points.get(0).getCpuUsage());
        assertEquals(42.0, points.get(0).getCpuMin());
        assertEquals(42.0, points.get(0).getCpuMax());
        assertEquals(T0, points.get(0).getCollectedAt(), "stamped with the bucket start");
    }
}
