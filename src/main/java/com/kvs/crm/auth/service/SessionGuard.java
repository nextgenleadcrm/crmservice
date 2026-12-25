package com.kvs.crm.auth.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.crm.auth.mobile.MobilePaths;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Runs after ms-core's JWT filter, on requests that carry a valid token. A token is refused once its user's token version
 * has moved on (a reset, a password change or a deactivation), and a user who must choose a new password can reach only the
 * calls that let them do it. A token of the mobile app is refused too once its session has ended (a sign-out), and its
 * session id is kept on the request. Not a Spring bean: WebSecurityConfig adds it to the security chain only.
 */
public class SessionGuard extends OncePerRequestFilter {

    /** Request attribute: the mobile session (UUID) the token belongs to. Absent for the web app. */
    public static final String MOBILE_SESSION = "crm.mobileSession";

    /** Calls a user may make while they still have a temporary password */
    private static final List<String> WHILE_CHANGING = List.of("/api/v1/auth/password", "/api/v1/auth/me", "/api/v1/auth/refresh",
            "/api/v1/auth/theme");

    private record Row(int tokenVersion, boolean active, boolean mustChange, boolean mobileOpen) {
    }

    /** What the guard reads of a token: "tv" (null on an older token), whether it is the app's, and the app's session id */
    private record TokenInfo(Integer tokenVersion, boolean mobile, UUID mobileSession) {
        static final TokenInfo NONE = new TokenInfo(null, false, null);
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public SessionGuard(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** The caller's mobile session, or null when the request is not from the mobile app */
    public static UUID mobileSession(HttpServletRequest request) {
        return (UUID) request.getAttribute(MOBILE_SESSION);
    }

    /** The app may still send its old access token when it signs in again, refreshes or signs out: those calls don't use it */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return MobilePaths.isPublic(request);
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
        TokenInfo token = read(header.substring(7).trim());
        List<Row> rows = jdbc.query(
                "SELECT u.token_version, u.active, u.must_change_password, EXISTS (SELECT 1 FROM common.mobile_session s "
                        + "WHERE s.id = CAST(? AS uuid) AND s.user_id = u.id AND s.revoked_at IS NULL) AS mobile_open "
                        + "FROM common.users u WHERE lower(u.email) = lower(?)",
                (rs, i) -> new Row(rs.getInt("token_version"), rs.getBoolean("active"), rs.getBoolean("must_change_password"),
                        rs.getBoolean("mobile_open")),
                token.mobileSession() == null ? null : token.mobileSession().toString(), auth.getName());
        if (token.tokenVersion() == null || rows.isEmpty() || !rows.get(0).active() || rows.get(0).tokenVersion() != token.tokenVersion()
                || (token.mobile() && !rows.get(0).mobileOpen())) {
            refuse(response, 401, "token_revoked", "Your session has ended. Sign in again.");
            return;
        }
        if (token.mobile()) {
            request.setAttribute(MOBILE_SESSION, token.mobileSession());
        }
        String uri = request.getRequestURI();
        boolean allowed = WHILE_CHANGING.stream().anyMatch(uri::endsWith);
        if (rows.get(0).mustChange() && !allowed) {
            refuse(response, 403, "password_change_required", "Choose a new password first.");
            return;
        }
        chain.doFilter(request, response);
    }

    /** The claims of a token that ms-core has already checked */
    private TokenInfo read(String token) {
        String[] parts = token.split("\\.");
        if (parts.length < 2) {
            return TokenInfo.NONE;
        }
        try {
            JsonNode claims = json.readTree(Base64.getUrlDecoder().decode(parts[1]));
            boolean mobile = claims.has("client") || claims.has("sid");
            return new TokenInfo(claims.has("tv") ? claims.get("tv").asInt() : null, mobile,
                    mobile ? UUID.fromString(claims.path("sid").asText()) : null);
        } catch (Exception e) {
            return TokenInfo.NONE;
        }
    }

    private void refuse(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write(json.writeValueAsString(Map.of("error", code, "message", message)));
    }
}
