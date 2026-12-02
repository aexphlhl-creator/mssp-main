package com.mspportal.backup.controller;

import com.mspportal.backup.dto.CommvaultStoragePolicyCopyResponse;
import com.mspportal.backup.entity.CommvaultStoragePolicyCopy;
import com.mspportal.backup.repository.CommvaultStoragePolicyCopyRepository;
import com.mspportal.backup.service.BackupServiceHelper;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/backup/storage-policies")
@PreAuthorize("@entitlement.has('BACKUP_BASIC')")
public class BackupStoragePolicyController {
    private final CommvaultStoragePolicyCopyRepository copies;
    private final BackupServiceHelper helper;

    public BackupStoragePolicyController(CommvaultStoragePolicyCopyRepository copies, BackupServiceHelper helper) {
        this.copies = copies;
        this.helper = helper;
    }

    @GetMapping
    public List<CommvaultStoragePolicyCopyResponse> list(@RequestParam(required = false) String tenantId) {
        return helper.withTenantImpersonationResult(tenantId, () -> copies.findAllByActiveTrueOrderByPolicyNameAscCopyNameAsc()
                .stream().map(this::response).toList());
    }

    private CommvaultStoragePolicyCopyResponse response(CommvaultStoragePolicyCopy copy) {
        return new CommvaultStoragePolicyCopyResponse(copy.getPolicyId(), copy.getPolicyName(), copy.getCopyId(),
                copy.getCopyName(), copy.getLibraryId(), copy.getLibraryName(), copy.getMediaAgentName(),
                copy.getRetentionDays(), copy.getLastSyncedAt(), copy.isActive());
    }
}
