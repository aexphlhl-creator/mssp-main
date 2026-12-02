package com.mspportal.auth.controller;

import com.mspportal.auth.dto.TenantGrantRequest;
import com.mspportal.auth.dto.TenantResponse;
import com.mspportal.auth.entity.User;
import com.mspportal.auth.entity.UserTenantGrant;
import com.mspportal.auth.repository.TenantRepository;
import com.mspportal.auth.repository.UserRepository;
import com.mspportal.auth.repository.UserTenantGrantRepository;
import com.mspportal.common.exception.ApiException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/v1/platform/users")
@PreAuthorize("hasAuthority('ROLE_PLATFORM_ADMIN')")
public class PlatformTenantAccessController {

    private final UserRepository userRepository;
    private final TenantRepository tenantRepository;
    private final UserTenantGrantRepository grantRepository;

    public PlatformTenantAccessController(UserRepository userRepository,
                                          TenantRepository tenantRepository,
                                          UserTenantGrantRepository grantRepository) {
        this.userRepository = userRepository;
        this.tenantRepository = tenantRepository;
        this.grantRepository = grantRepository;
    }

    private void verifySuperAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) throw ApiException.forbidden("Authentication required");
        User currentUser = userRepository.findByEmail(auth.getName())
                .orElseThrow(() -> ApiException.notFound("Current user not found"));
        if (!currentUser.isSuperAdmin()) {
            throw ApiException.forbidden("Super Admin privileges required to manage tenant grants");
        }
    }

    @GetMapping("/{userId}/tenant-grants")
    @Transactional(readOnly = true)
    public ResponseEntity<List<TenantResponse>> listGrants(@PathVariable UUID userId) {
        verifySuperAdmin();
        userRepository.findById(userId).orElseThrow(() -> ApiException.notFound("User not found"));

        List<UserTenantGrant> grants = grantRepository.findByUserId(userId);
        List<TenantResponse> responses = grants.stream()
                .map(g -> {
                    String name = tenantRepository.findByTenantIdentifier(g.getTenantIdentifier())
                            .map(com.mspportal.auth.entity.Tenant::getName)
                            .orElse(g.getTenantIdentifier());
                    return new TenantResponse(g.getTenantIdentifier(), name);
                })
                .collect(Collectors.toList());

        return ResponseEntity.ok(responses);
    }

    @PostMapping("/{userId}/tenant-grants")
    @Transactional
    public ResponseEntity<List<TenantResponse>> grantTenants(@PathVariable UUID userId,
                                                            @RequestBody TenantGrantRequest request) {
        verifySuperAdmin();
        User targetUser = userRepository.findById(userId)
                .orElseThrow(() -> ApiException.notFound("User not found"));

        if (request.getTenantIdentifiers() != null) {
            for (String tenantId : request.getTenantIdentifiers()) {
                if (tenantId == null || tenantId.isBlank()) continue;
                String trimmed = tenantId.trim();
                tenantRepository.findByTenantIdentifier(trimmed)
                        .orElseThrow(() -> ApiException.badRequest("Tenant does not exist: " + trimmed));

                if (!grantRepository.existsByUserIdAndTenantIdentifier(userId, trimmed)) {
                    UserTenantGrant grant = new UserTenantGrant();
                    grant.setUserId(userId);
                    grant.setTenantIdentifier(trimmed);
                    grantRepository.save(grant);
                }
            }
        }

        return listGrants(userId);
    }

    @DeleteMapping("/{userId}/tenant-grants/{tenantIdentifier}")
    @Transactional
    public ResponseEntity<Void> revokeTenant(@PathVariable UUID userId,
                                             @PathVariable String tenantIdentifier) {
        verifySuperAdmin();
        userRepository.findById(userId).orElseThrow(() -> ApiException.notFound("User not found"));

        grantRepository.findByUserIdAndTenantIdentifier(userId, tenantIdentifier)
                .ifPresent(grantRepository::delete);

        return ResponseEntity.noContent().build();
    }
}
