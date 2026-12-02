package com.mspportal.integrationcore.controller;

import com.mspportal.common.exception.ApiException;
import com.mspportal.integrationcore.entity.ProviderResourceMapping;
import com.mspportal.integrationcore.enums.ProviderResourceType;
import com.mspportal.integrationcore.service.ProviderResourceMappingService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/integration/mappings")
public class ProviderResourceMappingController {

    private final ProviderResourceMappingService mappingService;

    public ProviderResourceMappingController(ProviderResourceMappingService mappingService) {
        this.mappingService = mappingService;
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('PLATFORM_ADMIN', 'PLATFORM_TECH')") // same people who can run discovery
    public ResponseEntity<ProviderResourceMapping> createMapping(@RequestBody Map<String, Object> payload) {
        UUID providerConnectionId = UUID.fromString((String) payload.get("providerConnectionId"));
        ProviderResourceType resourceType = ProviderResourceType.valueOf((String) payload.get("resourceType"));
        if (resourceType == ProviderResourceType.DEVICE) {
            // import checks which tenant owns the host (HostOwnership); a link made here would skip that check
            throw ApiException.badRequest("Devices are linked to provider hosts by importing them (Devices → Import Devices)");
        }
        String externalResourceId = (String) payload.get("externalResourceId");
        String externalParentId = (String) payload.get("externalParentId");
        UUID internalResourceId = UUID.fromString((String) payload.get("internalResourceId"));

        ProviderResourceMapping mapping = mappingService.upsert(
                providerConnectionId, resourceType, externalResourceId, externalParentId, internalResourceId);

        return ResponseEntity.ok(mapping);
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('PLATFORM_ADMIN', 'PLATFORM_TECH')")
    public ResponseEntity<Void> deleteMapping(@PathVariable UUID id) {
        mappingService.delete(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/resource/{type}/{id}")
    public ResponseEntity<List<ProviderResourceMapping>> getMappingsForResource(
            @PathVariable ProviderResourceType type,
            @PathVariable UUID id) {
        return ResponseEntity.ok(mappingService.getMappingsForResource(type, id));
    }
}
