package com.mspportal.backup.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.mspportal.backup.enums.BackupRepositoryStatus;
import com.mspportal.backup.enums.BackupRepositoryType;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses only documented library and storage-policy fields; unknown capacity stays null. */
@Component
public class CommvaultStorageCatalog {
    private static final Pattern SIZE = Pattern.compile("(?i)^\\s*([0-9]+(?:\\.[0-9]+)?)\\s*(bytes?|[kmgtp]i?b)\\s*$");
    private final CommvaultClient client;

    public CommvaultStorageCatalog(CommvaultClient client) { this.client = client; }

    public record Library(String id, String name, BackupRepositoryType type, BackupRepositoryStatus status,
                          Long capacityBytes, Long usedBytes) {}
    public record PolicyCopy(String policyId, String policyName, String copyId, String copyName,
                             String libraryId, String libraryName, String mediaAgentName, Integer retentionDays) {}
    public record Catalog(List<Library> libraries, List<PolicyCopy> policyCopies, int policies,
                          List<String> warnings) {}

    public Catalog fetch(UUID connectionId) {
        JsonNode libraryList = client.get(connectionId, "/Library");
        JsonNode entries = libraryList == null ? null : libraryList.path("response");
        if (entries == null || entries.isMissingNode()) {
            throw new IllegalStateException("Commvault Library API returned an unexpected response.");
        }
        List<Library> libraries = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        for (JsonNode entry : values(entries)) {
            JsonNode entity = entry.path("entityInfo");
            String id = firstText(entity, "id", "libraryId");
            String name = firstText(entity, "name", "libraryName");
            if (!id.matches("[1-9][0-9]{0,18}") || name.isBlank()) {
                warnings.add("Skipped a library without a valid ID or name.");
                continue;
            }
            try {
                libraries.add(parseLibrary(id, name, client.get(connectionId, "/Library/" + id + "?propertyLevel=20")));
            } catch (RuntimeException ex) {
                warnings.add("Library " + id + " details unavailable; capacity was not imported.");
                libraries.add(new Library(id, name, BackupRepositoryType.OTHER, BackupRepositoryStatus.WARNING, null, null));
            }
        }

        List<PolicyCopy> copies = new ArrayList<>();
        int policyCount = 0;
        try {
            JsonNode policyList = client.get(connectionId, "/V2/StoragePolicy");
            JsonNode policies = policyList == null ? null : policyList.path("policies");
            if (policies == null || policies.isMissingNode()) {
                throw new IllegalStateException("Commvault StoragePolicy API returned an unexpected response.");
            }
            for (JsonNode policyEntry : values(policies)) {
                JsonNode policy = policyEntry.path("storagePolicy");
                String id = firstText(policy, "storagePolicyId", "id");
                String name = firstText(policy, "storagePolicyName", "name");
                if (!id.matches("[1-9][0-9]{0,18}") || name.isBlank()) {
                    warnings.add("Skipped a storage policy without a valid ID or name.");
                    continue;
                }
                policyCount++;
                try {
                    JsonNode detail = client.get(connectionId, "/V2/StoragePolicy/" + id + "?propertyLevel=10");
                    JsonNode details = detail == null ? null : detail.path("policies");
                    if (details == null || details.isMissingNode()) throw new IllegalStateException("Missing policy details");
                    for (JsonNode d : values(details)) {
                        for (JsonNode copy : values(d.path("copies"))) {
                            JsonNode copyEntity = copy.path("StoragePolicyCopy");
                            String copyId = firstText(copyEntity, "copyId", "id");
                            if (copyId.isBlank()) continue;
                            JsonNode library = copy.path("library");
                            JsonNode mediaAgent = copy.path("mediaAgent");
                            Integer retentionDays = nonNegativeInteger(copy.path("retentionRules").path("retainBackupDataForDays"));
                            copies.add(new PolicyCopy(id, name, copyId,
                                    firstText(copyEntity, "copyName", "name"),
                                    firstText(library, "libraryId", "id"),
                                    firstText(library, "libraryName", "name"),
                                    firstText(mediaAgent, "mediaAgentName", "name"), retentionDays));
                        }
                    }
                } catch (RuntimeException ex) {
                    warnings.add("Storage policy " + id + " copy details unavailable.");
                }
            }
        } catch (RuntimeException ex) {
            warnings.add("Storage policy list unavailable; libraries were still synced.");
        }
        return new Catalog(List.copyOf(libraries), List.copyOf(copies), policyCount, List.copyOf(warnings));
    }

    static Library parseLibrary(String id, String name, JsonNode detail) {
        JsonNode info = detail == null ? null : detail.path("libraryInfo");
        if (info == null || info.isMissingNode()) throw new IllegalStateException("Missing Commvault libraryInfo");
        String model = info.path("model").asText("").toLowerCase(Locale.ROOT);
        String libraryType = info.path("libraryType").asText("");
        BackupRepositoryType type = model.contains("cloud") ? BackupRepositoryType.CLOUD
                : "1".equals(libraryType) || "4".equals(libraryType) ? BackupRepositoryType.OTHER
                : "3".equals(libraryType) ? BackupRepositoryType.LOCAL : BackupRepositoryType.OTHER;
        JsonNode summary = info.path("magLibSummary");
        String online = summary.path("isOnline").asText(info.path("status").asText(""));
        BackupRepositoryStatus status = online.equalsIgnoreCase("Ready") || online.equalsIgnoreCase("Online")
                ? BackupRepositoryStatus.ONLINE : online.equalsIgnoreCase("No") || online.equalsIgnoreCase("Offline")
                ? BackupRepositoryStatus.OFFLINE : BackupRepositoryStatus.WARNING;
        Long capacity = type == BackupRepositoryType.LOCAL ? parseSize(summary.path("totalCapacity")) : null;
        Long free = type == BackupRepositoryType.LOCAL ? parseSize(summary.path("totalFreeSpace")) : null;
        Long used = capacity != null && free != null && free <= capacity ? capacity - free : null;
        return new Library(id, name, type, status, capacity, used);
    }

    static Long parseSize(JsonNode value) {
        if (value == null || value.isMissingNode() || value.isNull()) return null;
        String raw = value.asText("").trim();
        Matcher match = SIZE.matcher(raw);
        if (!match.matches()) return null;
        String unit = match.group(2).toUpperCase(Locale.ROOT);
        int power = switch (unit.charAt(0)) {
            case 'K' -> 1; case 'M' -> 2; case 'G' -> 3; case 'T' -> 4; case 'P' -> 5; default -> 0;
        };
        try {
            return new BigDecimal(match.group(1)).multiply(BigDecimal.valueOf(1024).pow(power))
                    .setScale(0, RoundingMode.HALF_UP).longValueExact();
        } catch (ArithmeticException ex) {
            return null;
        }
    }

    private static List<JsonNode> values(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return List.of();
        if (node.isArray()) {
            List<JsonNode> result = new ArrayList<>();
            node.forEach(result::add);
            return result;
        }
        return List.of(node);
    }

    private static String firstText(JsonNode node, String first, String second) {
        if (node == null) return "";
        String value = node.path(first).asText("").trim();
        return value.isEmpty() ? node.path(second).asText("").trim() : value;
    }

    private static Integer nonNegativeInteger(JsonNode node) {
        if (node == null || !node.canConvertToInt()) return null;
        int value = node.asInt();
        return value >= 0 ? value : null;
    }
}
