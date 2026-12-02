package com.mspportal.monitoring.service;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/**
 * Tickets still to work on (TicketStatus.UNRESOLVED), counted in SQL: monitoring cannot depend on the ticketing module.
 * A site or device with any of them cannot be deleted.
 */
final class UnresolvedTickets {

    private UnresolvedTickets() {
    }

    /** The tenant's unresolved tickets whose {@code column} (site_id or device_id) is {@code id}. */
    static long of(JdbcTemplate jdbc, String tenant, String column, UUID id) {
        Long tickets = jdbc.queryForObject("SELECT count(*) FROM tickets WHERE tenant_id = ? AND " + column + " = ?"
                + " AND status IN ('OPEN', 'IN_PROGRESS', 'PENDING_CUSTOMER', 'PENDING_VENDOR')", Long.class, tenant, id);
        return tickets != null ? tickets : 0;
    }
}
