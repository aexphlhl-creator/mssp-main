package com.mspportal.application;

import com.mspportal.backup.controller.CommvaultDiscoveryController;
import com.mspportal.backup.dto.CommvaultConsoleAlertItem;
import com.mspportal.backup.dto.CommvaultConsoleAlertsResponse;
import com.mspportal.backup.provider.CommvaultClient;
import com.mspportal.common.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(classes = MSPApplication.class, properties = {
        "spring.datasource.url=${MSP_PG_TEST_URL}",
        "spring.datasource.driver-class-name=org.postgresql.Driver",
        "spring.datasource.username=${DB_USER:postgres}",
        "spring.datasource.password=${DB_PASS:}",
        "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "MSP_PG_TEST_URL", matches = ".+")
class CommvaultConsoleAlertsIntegrationTest {

    @Autowired
    CommvaultClient commvaultClient;

    @Autowired
    CommvaultDiscoveryController controller;

    private static final UUID CONN_ID = UUID.fromString("a578d438-28fe-4858-abc7-8569be823ca7");

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    @Test
    void testLiveConsoleAlertsDiscovery() {
        // Direct client discovery test against Commvault lab
        CommvaultConsoleAlertsResponse clientRes = commvaultClient.listConsoleAlerts(CONN_ID, 50);
        assertNotNull(clientRes);
        System.out.println("Live Commvault Console Alerts: total=" + clientRes.totalAlerts()
                + ", new=" + clientRes.newAlerts() + ", fetched=" + clientRes.alerts().size());

        for (CommvaultConsoleAlertItem alert : clientRes.alerts()) {
            assertNotNull(alert.liveFeedId(), "liveFeedId must not be null");
            System.out.printf("Alert [feedId=%s, severity=%s, status=%s, job=%s, client=%s, name=%s, criteria=%s, time=%s]%n",
                    alert.liveFeedId(), alert.severity(), alert.status(), alert.jobId(),
                    alert.clientName(), alert.alertName(), alert.alertCriteria(), alert.detectedTime());
        }

        // Test controller endpoint with tenant context (tenant of connection a578d438-28fe-4858-abc7-8569be823ca7)
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("admin", "pass",
                        java.util.List.of(new SimpleGrantedAuthority("ROLE_PLATFORM_ADMIN"))));
        TenantContext.setCurrentTenant("SYS_ADMIN");
        CommvaultConsoleAlertsResponse controllerRes = controller.consoleAlerts(CONN_ID, 10);
        assertNotNull(controllerRes);
        assertTrue(controllerRes.alerts().size() <= 10);
    }
}
