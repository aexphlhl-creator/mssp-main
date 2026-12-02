package com.mspportal.integrationcore.exception;

/**
 * Some host groups saved as a connection's scope are no longer visible to the provider account: it lost read access
 * to them, or they were deleted. The provider then leaves their hosts out of its host list, so missing hosts prove
 * nothing; the sync fails the host step instead of marking them gone (docs/THIET_KE_METRIC_1_PHUT.md §9).
 */
public class HostScopeUnreadableException extends RuntimeException {
    public HostScopeUnreadableException(String message) {
        super(message);
    }
}
