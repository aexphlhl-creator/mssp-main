package com.mspportal.backup.dto;

public record CommvaultSubclientResponse(
        String subclientId,
        String subclientName,
        String clientId,
        String backupsetName,
        String appName,
        String instanceName
) {}
