package com.mspportal.security.dto;

import lombok.Data;
import java.util.List;
import com.mspportal.integrationcore.dto.ProviderCapabilityContext;

@Data
public class SecuritySummaryResponse {
    private long totalEvents;
    private long criticalEvents;
    private long highEvents;
    private long openEvents;

    // null when the plan lacks SECURITY_VULNERABILITY / SECURITY_ENDPOINT, as opposed to a real 0
    private Long totalVulnerabilities;
    private Long criticalVulnerabilities;
    private Long highVulnerabilities;
    private Long mediumVulnerabilities;
    private Long lowVulnerabilities;
    private Long vulnerableEndpoints;
    private Long protectedEndpoints;
    private Long warningEndpoints;
    private Long unknownEndpoints;

    private List<ProviderCapabilityContext> availableCapabilities;
    private List<SecurityEventResponse> recentEvents;
    private List<SecurityEndpointResponse> recentEndpoints;
}
