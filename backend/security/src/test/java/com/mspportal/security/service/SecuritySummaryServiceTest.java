package com.mspportal.security.service;

import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import com.mspportal.security.dto.SecuritySummaryResponse;
import com.mspportal.security.entity.SecurityEndpoint;
import com.mspportal.security.entity.Vulnerability;
import com.mspportal.security.enums.EndpointProtectionStatus;
import com.mspportal.security.enums.VulnerabilitySeverity;
import com.mspportal.security.repository.SecurityEndpointRepository;
import com.mspportal.security.repository.SecurityEventRepository;
import com.mspportal.security.repository.VulnerabilityRepository;
import com.mspportal.subscription.security.EntitlementEvaluator;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SecuritySummaryServiceTest {

    private final SecurityEventRepository events = mock(SecurityEventRepository.class);
    private final VulnerabilityRepository vulnerabilities = mock(VulnerabilityRepository.class);
    private final SecurityEndpointRepository endpoints = mock(SecurityEndpointRepository.class);
    private final EntitlementEvaluator entitlement = mock(EntitlementEvaluator.class);
    private final SecuritySummaryService service = new SecuritySummaryService(events, vulnerabilities, endpoints,
            mock(ProviderConnectionRepository.class), new SecurityServiceHelper(), entitlement);

    private static Vulnerability vulnerability(VulnerabilitySeverity severity) {
        Vulnerability v = new Vulnerability();
        v.setSeverity(severity);
        return v;
    }

    private static SecurityEndpoint endpoint(EndpointProtectionStatus status, int risk) {
        SecurityEndpoint e = new SecurityEndpoint();
        e.setProtectionStatus(status);
        e.setRiskScore(risk);
        e.setLastCheckAt(Instant.parse("2026-10-15T10:00:00Z"));
        return e;
    }

    @Test
    void planWithBothFeaturesGetsVulnerabilityAndEndpointFiguresIncludingHigh() {
        when(entitlement.has("SECURITY_VULNERABILITY")).thenReturn(true);
        when(entitlement.has("SECURITY_ENDPOINT")).thenReturn(true);
        when(vulnerabilities.findAll()).thenReturn(List.of(vulnerability(VulnerabilitySeverity.CRITICAL),
                vulnerability(VulnerabilitySeverity.HIGH), vulnerability(VulnerabilitySeverity.HIGH), vulnerability(VulnerabilitySeverity.LOW)));
        when(endpoints.findAll()).thenReturn(List.of(endpoint(EndpointProtectionStatus.PROTECTED, 5),
                endpoint(EndpointProtectionStatus.UNPROTECTED, 80)));

        SecuritySummaryResponse summary = service.getSummary(null);

        assertEquals(4L, summary.getTotalVulnerabilities());
        assertEquals(1L, summary.getCriticalVulnerabilities());
        assertEquals(2L, summary.getHighVulnerabilities());
        assertEquals(0L, summary.getMediumVulnerabilities());
        assertEquals(1L, summary.getLowVulnerabilities());
        assertEquals(1L, summary.getProtectedEndpoints());
        assertEquals(1L, summary.getVulnerableEndpoints());
        assertEquals(80, summary.getRecentEndpoints().get(0).getRiskScore(), "riskiest endpoint first");
    }

    @Test
    void planWithoutTheFeaturesGetsNullsAndTheDataIsNotRead() {
        when(entitlement.has("SECURITY_VULNERABILITY")).thenReturn(false);
        when(entitlement.has("SECURITY_ENDPOINT")).thenReturn(false);

        SecuritySummaryResponse summary = service.getSummary(null);

        assertNull(summary.getTotalVulnerabilities());
        assertNull(summary.getCriticalVulnerabilities());
        assertNull(summary.getHighVulnerabilities());
        assertNull(summary.getProtectedEndpoints());
        assertNull(summary.getVulnerableEndpoints());
        assertNull(summary.getRecentEndpoints());
        assertEquals(0, summary.getTotalEvents(), "events stay, they belong to SECURITY_BASIC/ALERTS");
        verify(vulnerabilities, never()).findAll();
        verify(endpoints, never()).findAll();
    }
}
