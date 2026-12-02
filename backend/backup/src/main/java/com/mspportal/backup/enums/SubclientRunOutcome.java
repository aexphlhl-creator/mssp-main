package com.mspportal.backup.enums;

public enum SubclientRunOutcome {
    LAST_RUN_SUCCESS,
    LAST_RUN_FAILED,
    LAST_RUN_WARNING,
    CANCELLED,
    RUNNING,
    PENDING,
    UNKNOWN,
    NO_RECORDED_EXECUTIONS_IN_DB
}
