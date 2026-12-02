package com.mspportal.integrationcore.exception;

/**
 * A history range holds more rows than one write slice may keep in memory (docs/THIET_KE_METRIC_1_PHUT.md §7, §11).
 * The caller halves the range; at one minute it is a configuration error, reported as METRICS_SLICE_TOO_LARGE.
 */
public class MetricHistoryTooLargeException extends RuntimeException {

    public MetricHistoryTooLargeException(String message) {
        super(message);
    }
}
