package com.mspportal.backup.dto;

/** Read-only CommCell client identity for an MSP operator to review before mapping resources. */
public record CommvaultClientResponse(
        String clientId,
        String clientName,
        String displayName,
        String hostName,
        String clientGuid) {
}
