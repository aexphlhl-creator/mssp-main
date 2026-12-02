package com.mspportal.integrationcore.enums;

/** Why a mapped resource has, or lacks, data from its provider after the last sync. */
public enum DataStatus {
    OK,
    PARTIAL,
    STALE,
    NO_DATA,
    UNSUPPORTED,
    SYNC_FAILED,
    NOT_MONITORED
}
