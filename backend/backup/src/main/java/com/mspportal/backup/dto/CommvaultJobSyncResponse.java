package com.mspportal.backup.dto;

public record CommvaultJobSyncResponse(int clientsSynced, int jobsCreated, int jobsUpdated,
                                       int executionsCreated, int executionsUpdated, int clientsWithMoreJobs) {}
