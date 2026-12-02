package com.mspportal.backup.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.backup.enums.BackupRepositoryStatus;
import com.mspportal.backup.enums.BackupRepositoryType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CommvaultStorageCatalogTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void importsDiskCapacityFromDocumentedHumanReadableSpaceFields() throws Exception {
        var detail = mapper.readTree("""
                {"libraryInfo":{"model":"Disk","libraryType":3,
                  "magLibSummary":{"totalCapacity":"227.94 GB","totalFreeSpace":"8.70 GB","isOnline":"Ready"}}}
                """);
        var library = CommvaultStorageCatalog.parseLibrary("108", "ADisk", detail);
        assertEquals(BackupRepositoryType.LOCAL, library.type());
        assertEquals(BackupRepositoryStatus.ONLINE, library.status());
        assertEquals(244748711363L, library.capacityBytes());
        assertEquals(235407157494L, library.usedBytes());
    }

    @Test
    void leavesCloudAndUnreportedCapacityUnknown() throws Exception {
        var cloud = mapper.readTree("""
                {"libraryInfo":{"model":"Cloud","libraryType":3,
                  "magLibSummary":{"totalCapacity":"N/A","totalFreeSpace":"N/A","isOnline":"Ready"}}}
                """);
        var library = CommvaultStorageCatalog.parseLibrary("269", "Cloud", cloud);
        assertEquals(BackupRepositoryType.CLOUD, library.type());
        assertNull(library.capacityBytes());
        assertNull(library.usedBytes());
        assertNull(CommvaultStorageCatalog.parseSize(mapper.readTree("\"N/A\"")));
    }

    @Test
    void doesNotInventUsageWhenFreeSpaceIsMissingOrExceedsCapacity() throws Exception {
        var detail = mapper.readTree("""
                {"libraryInfo":{"model":"Disk","libraryType":3,
                  "magLibSummary":{"totalCapacity":"10 GB","totalFreeSpace":"12 GB"}}}
                """);
        assertNull(CommvaultStorageCatalog.parseLibrary("1", "Disk", detail).usedBytes());
    }
}
