package com.mspportal.monitoring.service;

/** The run's lease expired or was taken (docs/THIET_KE_METRIC_1_PHUT.md §9): stop at once, write nothing more. */
public class LeaseLostException extends RuntimeException {

    public LeaseLostException(String message) {
        super(message);
    }
}
