package com.mspportal.integrationcore.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class NormalizedAlert {
    private String externalId;
    private String title;
    private String description;
    private String severity;
    /** The provider's own severity before folding into INFO/WARNING/CRITICAL, e.g. "4" / "High". */
    private String providerSeverity;
    private String providerSeverityLabel;
    private String status;
    private Instant occurredAt;
    private Instant recoveredAt;
    private String source;
    /** Someone already acknowledged it in the provider. */
    private boolean acknowledged;
    /** The provider hides it for now (Zabbix: maintenance, or suppressed by hand); it is shown and counted all the same. */
    private boolean suppressed;
    /** The provider's original object, kept as raw evidence. */
    private Object raw;
}
