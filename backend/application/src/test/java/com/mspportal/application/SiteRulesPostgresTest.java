package com.mspportal.application;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The site rules the database keeps (V48), on real PostgreSQL: unique site codes per tenant, tickets outliving their site. */
@EnabledIfEnvironmentVariable(named = "MSP_PG_TEST_URL", matches = ".+")
class SiteRulesPostgresTest extends SliceWriterPostgresFixture {

    @AfterEach
    void dropSitesAndTickets() {
        jdbc.update("DELETE FROM tickets WHERE tenant_id LIKE 'PG_TEST_%'");
        jdbc.update("DELETE FROM sites WHERE tenant_id LIKE 'PG_TEST_%'");
    }

    private UUID site(String tenant, String identifier) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO sites (id, tenant_id, name, identifier, status) VALUES (?, ?, 'pg-test site', ?, 'ACTIVE')", id, tenant, identifier);
        return id;
    }

    /** A7: two requests at once both pass the service's check; the index still lets only one code through. */
    @Test
    void theDatabaseKeepsSiteCodesUniquePerTenant() {
        site(TENANT, "HQ-01");

        assertThrows(DataIntegrityViolationException.class, () -> site(TENANT, "hq-01"));
        site("PG_TEST_B", "HQ-01"); // another tenant
        site(TENANT, null);
        site(TENANT, null); // no code twice
    }

    /** B6: a deleted site leaves its (resolved) tickets without a site instead of pointing at nothing. */
    @Test
    void deletingASiteLeavesItsTicketsWithoutASite() {
        UUID site = site(TENANT, null);
        UUID ticket = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO tickets (id, tenant_id, ticket_number, title, description, status, priority, category, source, site_id)
                VALUES (?, ?, ?, 'pg-test', 'pg-test', 'CLOSED', 'LOW', 'NETWORK', 'PORTAL', ?)""", ticket, TENANT, "PG-" + ticket, site);

        jdbc.update("DELETE FROM sites WHERE id = ?", site);

        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM tickets WHERE id = ?", Integer.class, ticket));
        assertNull(jdbc.queryForObject("SELECT site_id FROM tickets WHERE id = ?", UUID.class, ticket));
    }
}
