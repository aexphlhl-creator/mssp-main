package com.mspportal.integrationcore.dto;

import java.time.Instant;
import java.util.List;

/**
 * One device minute built from provider history (docs/THIET_KE_METRIC_1_PHUT.md §3, §4).
 *
 * @param minute            start of the UTC minute, the snapshot's identity; always {@code collectedAt} truncated to minutes
 * @param collectedAt       T, the latest measurement in the minute, at microsecond precision like the database
 * @param metrics           the metric rules applied to the last value of each item at T, stale values left out
 * @param sampleCount       items with a value used at T (one value each)
 * @param sampleFingerprint hash of the (itemid, clock, ns) of those values, sorted by itemid
 * @param sampleClockSum    sum of their clocks in milliseconds; a hint, not proof
 */
public record MetricSnapshot(Instant minute, Instant collectedAt, List<NormalizedMetric> metrics,
                             int sampleCount, long sampleFingerprint, long sampleClockSum) {
}
