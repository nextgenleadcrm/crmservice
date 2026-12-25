package com.kvs.crm.auth.mobile;

import com.kvs.core.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The rows of common.mobile_session: one per phone signed in to the mobile app, with its push token (docs/plans/32-mobile-app.md,
 * §5.1). A rep whose last phone goes away can't be alerted any more, so every method that takes a phone away also ends the rep's
 * "keep getting leads when the app is closed" (rep_profile.available_until, §5.2).
 */
@Component
public class MobileSessions {

    private static final Logger log = LoggerFactory.getLogger(MobileSessions.class);

    /** Still signed in. The token version covers a reset or a deactivation that this table has not heard of. */
    private static final String LIVE = "s.revoked_at IS NULL AND s.expires_at > ? AND u.active AND u.tenant_id = s.tenant_id "
            + "AND u.token_version = s.token_version";
    private static final String PHONES = "FROM common.mobile_session s JOIN common.users u ON u.id = s.user_id "
            + "WHERE s.push_token IS NOT NULL AND " + LIVE + " ";

    /** A phone that gets push alerts. Its text form leaves the push token out. */
    public record Phone(UUID sessionId, UUID userId, String pushToken) {
        @Override
        public String toString() {
            return "Phone[" + sessionId + "]";
        }
    }

    private record Owner(String tenantId, UUID userId) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;

    public MobileSessions(JdbcTemplate jdbc, TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.clock = clock;
    }

    // ===== Ending =====

    /** Ends one session: its tokens stop working and its phone gets no more alerts. Call it outside any transaction. */
    public void end(UUID sessionId) {
        List<Owner> ended = owners("UPDATE common.mobile_session SET revoked_at = ?, push_token = NULL, push_token_at = NULL "
                + "WHERE id = ? AND revoked_at IS NULL RETURNING tenant_id, user_id", now(), sessionId);
        phonesGone(ended);
    }

    /** Ends the session a refresh token belongs to, if there is one. Call it outside any transaction. */
    public void endByRefreshHash(String hash) {
        jdbc.queryForList("SELECT id FROM common.mobile_session WHERE refresh_hash = ? OR previous_hash = ?", UUID.class, hash, hash)
                .forEach(this::end);
    }

    /**
     * Ends the user's sessions after their password or account changed, in the same transaction when there is one (the tenant is
     * the user's own). {@code except} stays, and follows the new token version; null ends them all.
     */
    public void endAll(String tenantId, UUID userId, UUID except) {
        String keep = except == null ? null : except.toString();
        jdbc.update("UPDATE common.mobile_session SET revoked_at = ?, push_token = NULL, push_token_at = NULL "
                + "WHERE tenant_id = ? AND user_id = ? AND revoked_at IS NULL AND id IS DISTINCT FROM CAST(? AS uuid)", now(), tenantId, userId, keep);
        if (except != null) {
            jdbc.update("UPDATE common.mobile_session s SET token_version = u.token_version FROM common.users u "
                    + "WHERE s.id = ? AND s.user_id = ? AND u.id = s.user_id", except, userId);
        }
        TenantContext.runAs(tenantId, () -> stopAvailableWithoutPhone(userId));
    }

    // ===== Push tokens =====

    /**
     * Saves this phone's push token, or clears it (null). A token belongs to one phone, so it leaves any other session that has
     * it: somebody else, maybe of another tenant, signed in on this phone before. Call it outside any transaction.
     */
    public void setPushToken(UUID sessionId, String token) {
        List<Owner> changed = tx.execute(status -> {
            List<Owner> rows = new ArrayList<>();
            if (token != null) {
                // Two sessions that save the same token at once take turns, so neither meets the unique index
                jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> null, "push-token:" + token);
                rows.addAll(owners("UPDATE common.mobile_session SET push_token = NULL, push_token_at = NULL "
                        + "WHERE push_token = ? AND id <> ? RETURNING tenant_id, user_id", token, sessionId));
            }
            rows.addAll(owners("UPDATE common.mobile_session SET push_token = ?, push_token_at = ? "
                            + "WHERE id = ? AND revoked_at IS NULL AND push_token IS DISTINCT FROM ? RETURNING tenant_id, user_id",
                    token, token == null ? null : now(), sessionId, token));
            return rows;
        });
        phonesGone(changed);
    }

    /**
     * Expo said the phone no longer takes alerts. A token the app saved after {@code sentAt} is a new one, and stays. Call it
     * outside any transaction.
     */
    public void forgetPhone(UUID sessionId, Instant sentAt) {
        phonesGone(owners("UPDATE common.mobile_session SET push_token = NULL, push_token_at = NULL "
                + "WHERE id = ? AND push_token IS NOT NULL AND push_token_at <= ? RETURNING tenant_id, user_id", sessionId, Timestamp.from(sentAt)));
    }

    /** The user's phones, or with no user the phones of every manager and admin of the tenant */
    public List<Phone> phones(String tenantId, UUID userId) {
        String user = userId == null ? null : userId.toString();
        return jdbc.query("SELECT s.id, s.user_id, s.push_token " + PHONES + "AND s.tenant_id = ? "
                        + "AND CASE WHEN CAST(? AS uuid) IS NULL THEN u.role IN ('MANAGER', 'ADMIN') ELSE s.user_id = CAST(? AS uuid) END "
                        + "ORDER BY s.created_at",
                (rs, i) -> new Phone(rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class), rs.getString("push_token")),
                now(), tenantId, user, user);
    }

    /** Whether the user is signed in to the app on any phone, with alerts or without */
    public boolean usesApp(String tenantId, UUID userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM common.mobile_session s JOIN common.users u ON u.id = s.user_id "
                + "WHERE " + LIVE + " AND s.tenant_id = ? AND s.user_id = ?)", Boolean.class, now(), tenantId, userId));
    }

    public boolean hasPhone(UUID sessionId) {
        return sessionId != null && Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 " + PHONES + "AND s.id = ?)",
                Boolean.class, now(), sessionId));
    }

    // ===== Staying available =====

    /** After a session or a push token went away. Each user's rep_profile is in their own tenant's schema. */
    private void phonesGone(List<Owner> owners) {
        for (Owner owner : owners) {
            try {
                TenantContext.runAs(owner.tenantId(), () -> stopAvailableWithoutPhone(owner.userId()));
            } catch (RuntimeException e) {
                // A suspended tenant's schema can't be reached. Its reps get no leads anyway, and the sign-out itself is done.
                log.warn("Could not end the availability of user {}: {}", owner.userId(), e.getClass().getSimpleName());
            }
        }
    }

    private void stopAvailableWithoutPhone(UUID userId) {
        jdbc.update("UPDATE rep_profile SET available_until = NULL WHERE user_id = ? AND available_until IS NOT NULL "
                + "AND NOT EXISTS (SELECT 1 " + PHONES + "AND s.user_id = ?)", userId, now(), userId);
    }

    private List<Owner> owners(String sql, Object... args) {
        return jdbc.query(sql, (rs, i) -> new Owner(rs.getString("tenant_id"), rs.getObject("user_id", UUID.class)), args);
    }

    private Timestamp now() {
        return Timestamp.from(clock.instant());
    }
}
