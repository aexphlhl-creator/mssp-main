package com.mspportal.auth.security;

import com.mspportal.common.tenant.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.Set;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger AUDIT = LoggerFactory.getLogger("msp.audit");
    private static final Set<String> PLATFORM_ROLES = Set.of("ROLE_PLATFORM_ADMIN", "ROLE_PLATFORM_TECH");

    private final JwtTokenProvider tokenProvider;
    private final JdbcTemplate jdbc;

    public JwtAuthenticationFilter(JwtTokenProvider tokenProvider, JdbcTemplate jdbc) {
        this.tokenProvider = tokenProvider;
        this.jdbc = jdbc;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        TenantContext.clear(); // a thread never starts a request with another request's tenant
        try {
            String email = null;
            String sourceTenant = null;
            String targetTenant = null;
            String role = null;
            boolean superAdmin = false;
            boolean isAuthenticated = false;

            try {
                String jwt = getJwtFromRequest(request);

                if (StringUtils.hasText(jwt) && tokenProvider.validateToken(jwt)) {
                    email = tokenProvider.getEmailFromToken(jwt);
                    role = tokenProvider.getRoleFromToken(jwt);
                    sourceTenant = tokenProvider.getTenantIdFromToken(jwt);

                    UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                            email, null, Collections.singletonList(new SimpleGrantedAuthority(role)));
                    authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));

                    SecurityContextHolder.getContext().setAuthentication(authentication);
                    isAuthenticated = true;

                    if (PLATFORM_ROLES.contains(role)) {
                        Boolean isSuper = jdbc.query("SELECT is_super_admin FROM users WHERE email = ?",
                                rs -> rs.next() ? rs.getBoolean("is_super_admin") : false, email);
                        superAdmin = Boolean.TRUE.equals(isSuper);
                    }
                }
            } catch (Exception ex) {
                logger.error("Could not set user authentication in security context", ex);
            }

            String method = request.getMethod();
            String uri = request.getRequestURI();

            // Grant management endpoints: ONLY permitted if user is Super Admin
            if (isGrantManagementPath(uri)) {
                if (!isAuthenticated || !superAdmin) {
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    response.setContentType("text/plain;charset=UTF-8");
                    response.getWriter().write("Super Admin privileges required to manage tenant grants");
                    return;
                }
            }

            if (isAuthenticated && role != null) {
                if (PLATFORM_ROLES.contains(role)) {
                    String requested = request.getParameter("tenantId");

                    if (superAdmin) {
                        // Super Admin: can switch to any valid tenant, or defaults to sourceTenant (SYS_ADMIN)
                        if (StringUtils.hasText(requested)) {
                            String reqTenant = requested.trim();
                            Integer found = jdbc.query("SELECT 1 FROM tenants WHERE tenant_identifier = ?",
                                    rs -> rs.next() ? 1 : null, reqTenant);
                            if (found == null) {
                                response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
                                response.setContentType("text/plain;charset=UTF-8");
                                response.getWriter().write("Unknown tenant");
                                return;
                            }
                            targetTenant = reqTenant;
                        } else {
                            targetTenant = sourceTenant;
                        }
                        TenantContext.setCurrentTenant(targetTenant);
                    } else {
                        // Non-Super Platform User (MSP Admin / Tech)
                        if (StringUtils.hasText(requested)) {
                            String reqTenant = requested.trim();
                            Integer found = jdbc.query("SELECT 1 FROM tenants WHERE tenant_identifier = ?",
                                    rs -> rs.next() ? 1 : null, reqTenant);
                            if (found == null) {
                                response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
                                response.setContentType("text/plain;charset=UTF-8");
                                response.getWriter().write("Unknown tenant");
                                return;
                            }

                            // Check grant in user_tenant_grants
                            Integer granted = jdbc.query(
                                    "SELECT 1 FROM user_tenant_grants g JOIN users u ON u.id = g.user_id "
                                            + "WHERE u.email = ? AND g.tenant_identifier = ?",
                                    rs -> rs.next() ? 1 : null, email, reqTenant);
                            if (granted == null) {
                                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                                response.setContentType("text/plain;charset=UTF-8");
                                response.getWriter().write("Access to requested tenant is not granted");
                                return;
                            }
                            targetTenant = reqTenant;
                            TenantContext.setCurrentTenant(targetTenant);
                        } else {
                            // Non-super platform user without tenantId: NEVER gets SYS_ADMIN!
                            TenantContext.clear();

                            // Only exact permitted endpoints are allowed when tenantContext is null
                            if (!isPermittedWithoutTenant(method, uri)) {
                                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                                response.setContentType("text/plain;charset=UTF-8");
                                response.getWriter().write("Active granted tenant context is required to access business resources");
                                return;
                            }
                        }
                    }
                } else {
                    // Customer users: always scoped to their own tenant from JWT token
                    TenantContext.setCurrentTenant(sourceTenant);
                }
            }

            filterChain.doFilter(request, response);

            if (targetTenant != null && response.getStatus() < 400 && !targetTenant.equals(sourceTenant)) {
                AUDIT.info(String.format("[AUDIT] Platform user '%s' switched tenant context from '%s' to '%s' at %s",
                        email, sourceTenant, targetTenant, Instant.now()));
            }
        } finally {
            // Always clear the tenant context after the request completes
            TenantContext.clear();
        }
    }

    private boolean isPermittedWithoutTenant(String method, String uri) {
        if ("POST".equalsIgnoreCase(method) && uri.endsWith("/api/v1/auth/login")) {
            return true;
        }
        if ("GET".equalsIgnoreCase(method) && (uri.endsWith("/api/v1/auth/me") || uri.endsWith("/api/v1/auth/tenants"))) {
            return true;
        }
        return false;
    }

    private boolean isGrantManagementPath(String uri) {
        return uri != null && uri.contains("/api/v1/platform/users/") && uri.contains("/tenant-grants");
    }

    private String getJwtFromRequest(HttpServletRequest request) {
        String bearerToken = request.getHeader("Authorization");
        if (StringUtils.hasText(bearerToken) && bearerToken.startsWith("Bearer ")) {
            return bearerToken.substring(7);
        }
        return null;
    }
}
