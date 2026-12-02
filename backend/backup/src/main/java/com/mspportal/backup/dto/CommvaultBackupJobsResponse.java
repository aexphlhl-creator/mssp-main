package com.mspportal.backup.dto;

import java.util.List;

public record CommvaultBackupJobsResponse(int totalRecords, List<CommvaultBackupJobResponse> jobs) {}
