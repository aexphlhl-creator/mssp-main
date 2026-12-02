package com.mspportal.backup.dto;

import java.util.List;

public record CommvaultStorageSyncResponse(int librariesSynced, int librariesWithCapacity,
                                           int policiesSynced, int copiesSynced, List<String> warnings) {}
