package com.kvs.crm.auth.service;

import com.kvs.core.service.JwtTokenService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.domain.HostRules;
import com.kvs.crm.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Sign-in for the CRM: an email and password checked against common.users (BCrypt), and an ms-core token that lasts 30
 * minutes. The token carries the claims ms-core's JwtAuthenticationFilter reads: userId, tenantId and roles, plus "tv", the
 * user's token version. A reset, a password change or a deactivation moves the version on, and SessionGuard then refuses
 * the older tokens. In the platform, authservice takes this over; the token format stays the same.
 */
@Service
public class AuthService {

    public static final Duration TOKEN_TTL = Duration.ofMinutes(30);

    /** Returned to the web app. The token is the bearer for every later call. */
    public record Session(String accessToken, Instant expiresAt, Map<String, Object> user) {
    }

    /** An account as read for a sign-in. Its text form is the id only: a name or a password hash must never reach the log. */
    public record Account(UUID id, String name, String email, String role, String tenantId, String passwordHash, boolean active,
                          boolean hasPhoto, boolean mustChange, Instant tempExpires, int tokenVersion, String theme,
                          String tenantName) {
        @Override
        public String toString() {
            return "Account[" + id + "]";
        }
    }

    /** The web app's themes (docs/plans/13-themes.md). "system" follows the device. */
    public static final Set<String> THEMES = Set.of("system", "teal", "cosmic-light", "raghavan");

    private static final String COLUMNS = "id, name, email, role, tenant_id, password_hash, active, photo_key IS NOT NULL AS has_photo, "
            + "must_change_password, temp_password_expires_at, token_version, theme, "
            + "(SELECT t.display_name FROM common.tenant_schemas t WHERE t.tenant_id = users.tenant_id) AS tenant_name";

    private final JdbcTemplate jdbc;
    private final JwtTokenService tokens;
    private final LoginLimiter limiter;
    private final Clock clock;
    private final PasswordEncoder encoder = new BCryptPasswordEncoder();
    /** Matches a password against a hash that never matches, so an unknown email takes as long as a wrong password */
    private final String dummyHash = encoder.encode("not-a-real-password");

    private final HostRules hostRules;

    public AuthService(JdbcTemplate jdbc, JwtTokenService tokens, LoginLimiter limiter, Clock clock, HostRules hostRules) {
        this.jdbc = jdbc;
        this.tokens = tokens;
        this.limiter = limiter;
        this.clock = clock;
        this.hostRules = hostRules;
    }

    /** Signs in with no host rule (the host is unknown here, e.g. an internal call) */
    public Session login(String email, String password) {
        return login(email, password, null);
    }

    /**
     * Signs in with an email or a phone number (the sign-in name, sent as `email` for compatibility) and the password. {@code host}
     * is the address the request came in on; a correct password on another tenant's address is refused (docs/plans/25-multi-domain.md,
     * §5.4). The check comes after the password, so a wrong password gets the same answer on every address.
     */
    public Session login(String email, String password, String host) {
        return issue(checkPassword(email, password, host, false));
    }

    /**
     * The check behind every sign-in, web or mobile app: the limiter, the password, the temporary password's life and the host.
     * {@code mobile} is the app, which signs every tenant in on the platform host (docs/plans/32-mobile-app.md, §5.1).
     */
    public Account checkPassword(String email, String password, String host, boolean mobile) {
        String key = email == null ? "" : email.trim().toLowerCase();
        if (limiter.isLocked(key, clock.instant())) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_attempts", "Too many failed sign-ins. Try again in 15 minutes.");
        }
        Account account = accountByIdentifier(key);
        boolean ok;
        if (account == null) {
            encoder.matches(password == null ? "" : password, dummyHash);
            ok = false;
        } else {
            ok = account.active() && password != null && encoder.matches(password, account.passwordHash());
        }
        if (!ok) {
            limiter.recordFailure(key, clock.instant());
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid_credentials", "Email or password is not right");
        }
        if (account.mustChange() && account.tempExpires() != null && !clock.instant().isBefore(account.tempExpires())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "temporary_password_expired",
                    "This temporary password has expired. Ask your manager for a new one.");
        }
        requireHost(host, account.tenantId(), mobile);
        limiter.clear(key);
        jdbc.update("UPDATE common.users SET last_login_at = now() WHERE id = ?", account.id());
        return account;
    }

    /** Refuses an address that may not serve the tenant (docs/plans/25-multi-domain.md, §5.4). A null host is not checked. */
    public void requireHost(String host, String tenantId, boolean mobile) {
        if (host == null) {
            return;
        }
        HostRules.Check check = hostRules.check(host, tenantId, mobile);
        if (hostRules.refuses(check, host, tenantId)) {
            if (check.verdict() == HostRules.Verdict.WRONG_DOMAIN) {
                throw ApiException.forbidden("wrong_domain", "Sign in at " + check.address() + " to use this account.");
            }
            throw new ApiException(HttpStatus.FORBIDDEN, "unknown_host", "This address is not set up for Lead Desk.");
        }
    }

    /** What forgot-password needs of an account: its id, tenant, the phone's digits (empty when none) and whether it is active */
    public record Recovery(UUID id, String tenantId, String phone, boolean active) {
    }

    /** The account a sign-in name (email or phone) points to, for forgot-password. Empty when none matches. */
    public Optional<Recovery> findForRecovery(String identifier) {
        String key = identifier == null ? "" : identifier.trim().toLowerCase();
        if (key.isBlank()) {
            return Optional.empty();
        }
        Account account = accountByIdentifier(key);
        if (account == null) {
            return Optional.empty();
        }
        String phone = jdbc.queryForObject("SELECT phone_e164 FROM common.users WHERE id = ?", String.class, account.id());
        String digits = phone == null ? "" : phone.replaceAll("\\D", "");
        return Optional.of(new Recovery(account.id(), account.tenantId(), digits, account.active()));
    }

    /** A password reset ends a sign-in lock on the same name: the user has proved who they are */
    public void clearSignInLock(String identifier) {
        limiter.clear(identifier == null ? "" : identifier.trim().toLowerCase());
    }

    /** A fresh token for the signed-in user. The user must still be active. */
    public Session refresh(UserRef caller) {
        Account account = accountById(caller.id());
        if (account == null || !account.active()) {
            throw ApiException.forbidden("invalid_session", "The account is no longer active");
        }
        return issue(account);
    }

    public Map<String, Object> me(UserRef caller) {
        Account account = accountById(caller.id());
        if (account == null) {
            throw ApiException.notFound();
        }
        Map<String, Object> user = profile(account);
        // The signed-in user's own mobile number, for the Me page (view only). Sign-in responses leave it out.
        String phone = jdbc.queryForObject("SELECT phone_e164 FROM common.users WHERE id = ?", String.class, account.id());
        user.put("phone", phone == null ? "" : phone);
        return user;
    }

    /** Saves the caller's own theme. Allowed while a temporary password must still be changed. */
    public void setTheme(UserRef caller, String theme) {
        if (theme == null || !THEMES.contains(theme)) {
            throw ApiException.badRequest("unknown_theme", "Pick one of: " + String.join(", ", THEMES.stream().sorted().toList()));
        }
        jdbc.update("UPDATE common.users SET theme = ? WHERE id = ?", theme, caller.id());
    }

    /** The account as it is now, active or not. Empty when it is gone. */
    public Optional<Account> account(UUID id) {
        return Optional.ofNullable(accountById(id));
    }

    /** An access token of the mobile app: as the web app's, and tied to its session, so ending the session ends the token */
    public Session issueMobile(Account account, UUID mobileSession) {
        return issue(account, Map.of("client", "mobile", "sid", mobileSession.toString()));
    }

    private Session issue(Account account) {
        return issue(account, Map.of());
    }

    private Session issue(Account account, Map<String, Object> more) {
        Instant expires = clock.instant().plus(TOKEN_TTL);
        Map<String, Object> claims = new HashMap<>(more);
        claims.put("userId", account.id().toString());
        claims.put("tenantId", account.tenantId());
        claims.put("roles", List.of("ROLE_" + account.role()));
        claims.put("tv", account.tokenVersion());
        String token = tokens.generateToken(account.email(), claims, TOKEN_TTL.toMillis());
        return new Session(token, expires, profile(account));
    }

    private Map<String, Object> profile(Account account) {
        Map<String, Object> user = new HashMap<>(Map.of(
                "id", account.id().toString(),
                "name", account.name(),
                "email", account.email(),
                "role", account.role(),
                "tenantId", account.tenantId(),
                "photo", account.hasPhoto(),
                "mustChangePassword", account.mustChange(),
                "theme", account.theme(),
                "tenantName", account.tenantName() == null ? "" : account.tenantName()));
        // Only a tenant with its own address has it. The mobile app opens web pages there: the platform host refuses those accounts.
        String webAddress = hostRules.ownAddress(account.tenantId());
        if (webAddress != null) {
            user.put("webAddress", webAddress);
        }
        return user;
    }

    /**
     * The sign-in name: an email (it has an @), or a phone number. A phone matches on its digits, compared by the last 10,
     * so "+91 99000 00091", "9900000091" and "919900000091" all match. A phone shared by two accounts matches neither.
     */
    private Account accountByIdentifier(String identifier) {
        if (identifier.contains("@")) {
            return accountByEmail(identifier);
        }
        String digits = identifier.replaceAll("\\D", "");
        if (digits.length() < 10) {
            return null;
        }
        List<Account> rows = jdbc.query("SELECT " + COLUMNS + " FROM common.users "
                        + "WHERE phone_e164 IS NOT NULL AND RIGHT(regexp_replace(phone_e164, '[^0-9]', '', 'g'), 10) = ? LIMIT 2",
                (rs, i) -> readAccount(rs), digits.substring(digits.length() - 10));
        return rows.size() == 1 ? rows.get(0) : null;
    }

    private Account accountByEmail(String lowerEmail) {
        List<Account> rows = jdbc.query("SELECT " + COLUMNS + " FROM common.users WHERE lower(email) = ?",
                (rs, i) -> readAccount(rs), lowerEmail);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Account accountById(UUID id) {
        List<Account> rows = jdbc.query("SELECT " + COLUMNS + " FROM common.users WHERE id = ?",
                (rs, i) -> readAccount(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Account readAccount(ResultSet rs) throws SQLException {
        java.sql.Timestamp expires = rs.getTimestamp("temp_password_expires_at");
        return new Account(
                rs.getObject("id", UUID.class),
                rs.getString("name"),
                rs.getString("email"),
                rs.getString("role"),
                rs.getString("tenant_id"),
                rs.getString("password_hash"),
                rs.getBoolean("active"),
                rs.getBoolean("has_photo"),
                rs.getBoolean("must_change_password"),
                expires == null ? null : expires.toInstant(),
                rs.getInt("token_version"),
                rs.getString("theme"),
                rs.getString("tenant_name"));
    }
}
