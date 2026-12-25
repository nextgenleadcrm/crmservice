package com.kvs.crm.auth.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.mobile.MobileSessions;
import com.kvs.crm.auth.service.AuthService.Recovery;
import com.kvs.crm.domain.HostRules;
import com.kvs.crm.web.ApiException;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Forgot password (plan 12, Phase 3). The user gives an email or phone; if an active account matches and has a phone, a
 * 6-digit code goes to that phone on WhatsApp. The user enters the code with a new password.
 * <ul>
 *   <li>The answer to a request is the same whether or not an account matches, so the form cannot tell who has an account.
 *       The WhatsApp send runs on its own thread, so a slow send does not show either.</li>
 *   <li>A code lasts 10 minutes, works once, and is stored only as a BCrypt hash. Five wrong tries use it up.</li>
 *   <li>At most 3 codes an hour per user. A new code replaces any earlier one.</li>
 *   <li>A successful reset ends every session of the user (token version) and records PASSWORD_RECOVERED in the audit.</li>
 * </ul>
 */
@Service
public class PasswordRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(PasswordRecoveryService.class);

    public static final Duration CODE_LIFETIME = Duration.ofMinutes(10);
    public static final int MAX_TRIES = 5;
    public static final int MAX_CODES_PER_HOUR = 3;

    private static final SecureRandom RANDOM = new SecureRandom();

    /** The answer to every request, whether or not the name matches an account */
    public static final String REQUEST_ANSWER = "If an account matches, a code has been sent to its WhatsApp number.";

    private final JdbcTemplate jdbc;
    private final AuthService auth;
    private final RecoveryCodeSender sender;
    private final Clock clock;
    private final HostRules hostRules;
    private final MobileSessions mobileSessions;
    private final PasswordEncoder encoder = new BCryptPasswordEncoder();
    /** Sends run here, so the answer does not wait for WhatsApp */
    private final ExecutorService sends = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "password-recovery-send");
        t.setDaemon(true);
        return t;
    });

    public PasswordRecoveryService(JdbcTemplate jdbc, AuthService auth, RecoveryCodeSender sender, Clock clock,
                                   HostRules hostRules, MobileSessions mobileSessions) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.sender = sender;
        this.clock = clock;
        this.hostRules = hostRules;
        this.mobileSessions = mobileSessions;
    }

    @PreDestroy
    void stop() {
        sends.shutdown();
    }

    /**
     * A code for the account the name points to, sent on WhatsApp. Returns nothing, so every caller gets the same answer.
     * A request on another tenant's address (or an unknown one, in enforce mode) gets the same answer and no code. {@code mobile} is
     * the app, which works on the platform host for every tenant, as its sign-in does (docs/plans/32-mobile-app.md, §5.1).
     */
    public void request(String identifier, String host, boolean mobile) {
        Optional<Recovery> found = auth.findForRecovery(identifier);
        if (found.isEmpty() || !found.get().active() || found.get().phone().isEmpty()) {
            return;
        }
        Recovery who = found.get();
        if (refusedOn(host, who, mobile)) {
            return;
        }
        Instant now = clock.instant();
        Integer recent = jdbc.queryForObject(
                "SELECT count(*) FROM common.password_recovery WHERE user_id = ? AND created_at > ?",
                Integer.class, who.id(), Timestamp.from(now.minus(Duration.ofHours(1))));
        if (recent != null && recent >= MAX_CODES_PER_HOUR) {
            return;
        }
        String code = newCode();
        // A new code replaces every earlier one still open
        jdbc.update("UPDATE common.password_recovery SET consumed_at = ? WHERE user_id = ? AND consumed_at IS NULL",
                Timestamp.from(now), who.id());
        jdbc.update("INSERT INTO common.password_recovery (user_id, tenant_id, code_hash, attempts, expires_at, created_at) "
                        + "VALUES (?, ?, ?, 0, ?, ?)",
                who.id(), who.tenantId(), encoder.encode(code), Timestamp.from(now.plus(CODE_LIFETIME)), Timestamp.from(now));
        sends.execute(() -> deliver(who, code));
    }

    /** True when the request's host may not serve the account's tenant (plan 25, §8). A null host is not checked. */
    private boolean refusedOn(String host, Recovery who, boolean mobile) {
        if (host == null) {
            return false;
        }
        return hostRules.refuses(hostRules.check(host, who.tenantId(), mobile), host, who.tenantId());
    }

    /**
     * Sets a new password with the code sent for the name. Every wrong answer counts as a try; the code works once.
     * @throws ApiException invalid_code (400), too_many_attempts (429), weak_password or same_password (400)
     */
    public void confirm(String identifier, String code, String newPassword, String host, boolean mobile) {
        UserAdminService.requirePassword(newPassword);
        Recovery who = auth.findForRecovery(identifier)
                .filter(Recovery::active)
                .filter(found -> !refusedOn(host, found, mobile))
                .orElseThrow(PasswordRecoveryService::invalidCode);
        Instant now = clock.instant();
        List<Pending> pending = jdbc.query(
                "SELECT id, code_hash FROM common.password_recovery WHERE user_id = ? AND consumed_at IS NULL AND expires_at > ? "
                        + "ORDER BY created_at DESC LIMIT 1",
                (rs, i) -> new Pending(rs.getObject("id", UUID.class), rs.getString("code_hash")), who.id(), Timestamp.from(now));
        if (pending.isEmpty()) {
            throw invalidCode();
        }
        Pending current = pending.get(0);
        // Counted before the check, so parallel guesses cannot get past the limit
        List<Integer> tries = jdbc.queryForList(
                "UPDATE common.password_recovery SET attempts = attempts + 1 WHERE id = ? AND attempts < ? RETURNING attempts",
                Integer.class, current.id(), MAX_TRIES);
        if (tries.isEmpty()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_attempts",
                    "Too many wrong codes. Ask for a new code.");
        }
        if (code == null || !encoder.matches(code.trim(), current.hash())) {
            throw invalidCode();
        }
        String hash = jdbc.queryForObject("SELECT password_hash FROM common.users WHERE id = ?", String.class, who.id());
        if (encoder.matches(newPassword, hash)) {
            throw ApiException.badRequest("same_password", "Choose a password different from the current one");
        }
        // Only one request can use a code, even if two arrive together
        List<UUID> used = jdbc.queryForList(
                "UPDATE common.password_recovery SET consumed_at = ? WHERE id = ? AND consumed_at IS NULL RETURNING id",
                UUID.class, Timestamp.from(now), current.id());
        if (used.isEmpty()) {
            throw invalidCode();
        }
        jdbc.update("UPDATE common.users SET password_hash = ?, must_change_password = false, temp_password_expires_at = NULL, "
                + "token_version = token_version + 1 WHERE id = ?", encoder.encode(newPassword), who.id());
        mobileSessions.endAll(who.tenantId(), who.id(), null);
        // The recovery is found across tenants, so the user's tenant is set here for the tenant's own log (S6)
        TenantContext.runAs(who.tenantId(), () -> jdbc.update(
                "INSERT INTO user_audit (tenant_id, actor_id, target_id, action) VALUES (?, ?, ?, 'PASSWORD_RECOVERED')",
                who.tenantId(), who.id(), who.id()));
        auth.clearSignInLock(identifier);
    }

    private void deliver(Recovery who, String code) {
        try {
            sender.send(who.tenantId(), who.phone(), code);
        } catch (RuntimeException e) {
            // The code is never logged; the reason is the exception type only
            log.warn("Password recovery code not sent to user {}: {}", who.id(), e.getClass().getSimpleName());
        }
    }

    /** Six digits, the first never 0 */
    static String newCode() {
        return String.format("%06d", 100_000 + RANDOM.nextInt(900_000));
    }

    private static ApiException invalidCode() {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid_code",
                "The code is not right, or it has expired. Ask for a new code.");
    }

    private record Pending(UUID id, String hash) {
    }
}
