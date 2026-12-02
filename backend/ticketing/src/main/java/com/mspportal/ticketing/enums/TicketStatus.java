package com.mspportal.ticketing.enums;

public enum TicketStatus {
    OPEN,
    IN_PROGRESS,
    PENDING_CUSTOMER,
    PENDING_VENDOR,
    RESOLVED,
    CLOSED,
    CANCELLED;

    /** Work still to do: the ticket is neither resolved, closed nor cancelled. */
    public static final java.util.Set<TicketStatus> UNRESOLVED = java.util.EnumSet.of(OPEN, IN_PROGRESS, PENDING_CUSTOMER, PENDING_VENDOR);
}
