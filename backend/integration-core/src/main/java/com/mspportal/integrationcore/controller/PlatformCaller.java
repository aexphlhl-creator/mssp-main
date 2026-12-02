package com.mspportal.integrationcore.controller;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Set;

/** MSP staff (platform admin or tech) see provider internals; customers get only what their pages use. */
final class PlatformCaller {

    private static final Set<String> ROLES = Set.of("ROLE_PLATFORM_ADMIN", "ROLE_PLATFORM_TECH");

    private PlatformCaller() {
    }

    static boolean is() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> ROLES.contains(a.getAuthority()));
    }
}
