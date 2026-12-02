package com.mspportal.monitoring.controller;

import com.mspportal.monitoring.dto.CreateSiteRequest;
import com.mspportal.monitoring.dto.SiteResponse;
import com.mspportal.monitoring.dto.UpdateSiteRequest;
import com.mspportal.monitoring.service.SiteService;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1/monitoring/sites")
@PreAuthorize("@entitlement.has('MONITORING_BASIC')")
public class SiteController {

    // Sites group the devices the MSP imports, so like devices only the MSP creates, edits or deletes them
    private static final String MSP_WRITE = "hasAnyRole('PLATFORM_ADMIN', 'PLATFORM_TECH') and @entitlement.has('MONITORING_BASIC')";

    private final SiteService siteService;

    public SiteController(SiteService siteService) {
        this.siteService = siteService;
    }

    @PreAuthorize(MSP_WRITE)
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public SiteResponse createSite(@Valid @RequestBody CreateSiteRequest request,
                                   @RequestParam(required = false) String tenantId) {
        return siteService.createSite(request, tenantId);
    }

    @GetMapping
    public List<SiteResponse> listSites(@RequestParam(required = false) String tenantId,
                                        @RequestParam(required = false) String status) {
        return siteService.listSites(tenantId, status);
    }

    @GetMapping("/{id}")
    public SiteResponse getSite(@PathVariable UUID id,
                                @RequestParam(required = false) String tenantId) {
        return siteService.getSite(id, tenantId);
    }

    @PreAuthorize(MSP_WRITE)
    @PatchMapping("/{id}")
    public SiteResponse updateSite(@PathVariable UUID id,
                                   @RequestBody UpdateSiteRequest request,
                                   @RequestParam(required = false) String tenantId) {
        return siteService.updateSite(id, request, tenantId);
    }

    @PreAuthorize(MSP_WRITE)
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteSite(@PathVariable UUID id,
                           @RequestParam(required = false) String tenantId) {
        // §16: the delete's transaction may be the one PostgreSQL ends to break a deadlock; run it once more, anew
        com.mspportal.common.db.DeadlockRetry.once("Deleting site " + id, () -> siteService.deleteSite(id, tenantId));
    }
}
