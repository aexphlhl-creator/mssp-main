package com.mspportal.backup.dto;

import java.time.Instant;

public record CommvaultStoragePolicyCopyResponse(
        String policyId, String policyName, String copyId, String copyName,
        String libraryId, String libraryName, String mediaAgentName, Integer retentionDays,
        Instant lastSyncedAt, boolean active) {
    public CommvaultStoragePolicyCopyResponse(String policyId, String policyName, String copyId, String copyName,
                                             String libraryId, String libraryName, String mediaAgentName, Integer retentionDays,
                                             Instant lastSyncedAt) {
        this(policyId, policyName, copyId, copyName, libraryId, libraryName, mediaAgentName, retentionDays, lastSyncedAt, true);
    }
}
