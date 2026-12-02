package com.mspportal.integrationcore.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class NormalizedMetric {
    private String metricName;
    private Double value;
    private String unit;
    private Instant timestamp;
    private String source;
    /** "OK" for a current value, "STALE" for the provider's last value when it is too old to show; null means OK. */
    private String status;
    /** What the value was computed from in the provider (e.g. the Zabbix items, without their values). */
    private Object raw;
}
