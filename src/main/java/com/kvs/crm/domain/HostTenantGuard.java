package com.kvs.crm.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.crm.auth.mobile.MobilePaths;
import com.kvs.crm.auth.service.SessionGuard;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Base64;
import java.util.Map;

/**
 * Refuses a signed-in request whose host isn't the token's tenant's (docs/plans/25-multi-domain.md, §8). Runs after
 * {@code SessionGuard}, so only requests with a valid token reach it. Not a Spring bean: WebSecurityConfig adds it to the chain.
 *
 * <p>Sign-in, sign-in branding, the webhooks, the health probe and the internal certificate check are not signed in, so they are
 * not checked here.</p>
 */
public class HostTenantGuard extends OncePerRequestFilter {

    private final HostRules rules;
    private final ObjectMapper json;

    public HostTenantGuard(HostRules rules, ObjectMapper json) {
        this.rules = rules;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return rules.mode() == HostRules.Mode.OFF
                || uri.startsWith("/actuator") || uri.endsWith("/api/v1/auth/tls-allowed") || uri.contains("/api/v1/public/webhooks/")
                || uri.endsWith("/api/v1/auth/login") || uri.contains("/api/v1/auth/password-recovery/") || MobilePaths.isPublic(request)
                || uri.endsWith("/api/v1/auth/branding") || uri.contains("/api/v1/auth/branding/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String header = request.getHeader("Authorization");
        if (auth == null || !auth.isAuthenticated() || header == null || !header.startsWith("Bearer ")) {
            chain.doFilter(request, response);
            return;
        }
        String tenant = tenantClaim(header.substring(7).trim());
        String host = request.getServerName();
        // SessionGuard has marked the mobile app's tokens: the platform host serves them for every tenant
        HostRules.Check check = rules.check(host, tenant, SessionGuard.mobileSession(request) != null);
        if (rules.refuses(check, host, tenant)) {
            if (check.verdict() == HostRules.Verdict.WRONG_DOMAIN) {
                refuse(response, 403, "wrong_domain", "Sign in at " + check.address() + " to use this account.");
            } else {
                refuse(response, 403, "unknown_host", "This address is not set up for Lead Desk.");
            }
            return;
        }
        chain.doFilter(request, response);
    }

    /** The "tenantId" claim of a token that ms-core has already checked, or null */
    private String tenantClaim(String token) {
        String[] parts = token.split("\\.");
        if (parts.length < 2) {
            return null;
        }
        try {
            JsonNode claims = json.readTree(Base64.getUrlDecoder().decode(parts[1]));
            return claims.hasNonNull("tenantId") ? claims.get("tenantId").asText() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private void refuse(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write(json.writeValueAsString(Map.of("error", code, "message", message)));
    }
}
