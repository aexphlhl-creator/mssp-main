package com.mspportal.integrationcore.dto;

import java.util.List;
import java.util.Map;

/** Per-minute snapshots of several resources, oldest first per external ID. */
public record MetricHistory(Map<String, List<MetricSnapshot>> snapshotsByResource) {

    public static final MetricHistory EMPTY = new MetricHistory(Map.of());
}
