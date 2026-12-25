package com.kvs.crm.auth.mobile;

import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.AuthService.Account;
import com.kvs.crm.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sessions of the mobile app (docs/plans/32-mobile-app.md, §5.1): the web app's sign-in and 30-minute access token, plus a refresh
 * token that keeps the phone signed in for 30 days from its last use.
 * <ul>
 *   <li>A refresh token works once. Only its SHA-256 is in the database.</li>
 *   <li>The token before it works for 60 more seconds, for a phone that lost the answer. It gets the <em>same</em> new token
 *       again: a second new one would end the first, and with a slow network or two refreshes at once either may be the one
 *       the phone keeps.</li>
 *   <li>After the 60 seconds the old token may be a stolen copy, so using it ends the session. That holds for every token the
 *       session ever had: a token names its session ("&lt;session id&gt;.&lt;random&gt;"), so one that the row no longer knows still
 *       ends it. A thief who has refreshed twice is found out when the phone comes back with its own token.</li>
 *   <li>A reset, a deactivation or a password change moves the user's token version, and the session ends with it.</li>
 * </ul>
 */
@Service
public class MobileAuthService {

    static final Duration LIFETIME = Duration.ofDays(30);
    static final Duration PREVIOUS_ACCEPTED = Duration.ofSeconds(60);
    private static final Set<String> PLATFORMS = Set.of("ANDROID", "IOS");
    private static final int MAX_DEVICE_NAME = 100;
    private static final int MAX_VERSION = 30;
    private static final SecureRandom RANDOM = new SecureRandom();

    private record Row(UUID id, UUID userId, String tenantId, String refreshHash, Instant rotatedAt, int tokenVersion,
                       Instant expiresAt, Instant revokedAt) {
    }

    /** A refresh token given a moment ago. In memory only, for {@link #PREVIOUS_ACCEPTED}; see {@link #tokenForRepeat}. */
    private record Given(String token, Instant until) {
    }

    /** What a refresh came to: the answer, or none and the session to end (null when the token is unknown) */
    private record Outcome(Map<String, Object> answer, UUID ends) {
    }

    private final JdbcTemplate jdbc;
    private final AuthService auth;
    private final MobileSessions sessions;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Map<UUID, Given> given = new ConcurrentHashMap<>();

    public MobileAuthService(JdbcTemplate jdbc, AuthService auth, MobileSessions sessions, TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.sessions = sessions;
        this.tx = tx;
        this.clock = clock;
    }

    /** Whether a call names one of the app's platforms */
    public static boolean isApp(String platform) {
        return platform != null && PLATFORMS.contains(platform);
    }

    /** Signs in as the web app does, with the same rules and answers, and starts a session for this phone */
    public Map<String, Object> login(String identifier, String password, String platform, String deviceName, String appVersion, String host) {
        if (identifier == null || identifier.isBlank() || password == null || password.isEmpty()
                || !isApp(platform)) {
            throw ApiException.badRequest("bad_request", "identifier, password and platform (ANDROID or IOS) are required");
        }
        Account account = auth.checkPassword(identifier, password, host, true);
        UUID id = UUID.randomUUID();
        String token = newToken(id);
        Instant now = clock.instant();
        Instant expires = now.plus(LIFETIME);
        jdbc.update("INSERT INTO common.mobile_session (id, user_id, tenant_id, refresh_hash, token_version, platform, device_name, "
                        + "app_version, created_at, last_used_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, account.id(), account.tenantId(), hash(token), account.tokenVersion(), platform, clip(deviceName, MAX_DEVICE_NAME),
                clip(appVersion, MAX_VERSION), Timestamp.from(now), Timestamp.from(now), Timestamp.from(expires));
        return answer(account, id, token, expires);
    }

    /**
     * A new pair for a refresh token.
     * @throws ApiException session_ended (401): the app must sign in again. Any other failure leaves the session as it was.
     */
    public Map<String, Object> refresh(String refreshToken, String appVersion, String host) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw sessionEnded();
        }
        String hash = hash(refreshToken);
        Outcome outcome = tx.execute(status -> {
            // The row lock makes two refreshes take turns: the second sees what the first did
            Row row = lock("refresh_hash = ? OR previous_hash = ?", hash, hash);
            if (row == null) {
                // Not in use and not the one before: an old token of the session it names, or a made-up one
                return new Outcome(null, sessionIn(refreshToken));
            }
            if (row.revokedAt() != null) {
                return new Outcome(null, null);
            }
            Instant now = clock.instant();
            boolean repeat = !hash.equals(row.refreshHash());
            Account account = auth.account(row.userId()).orElse(null);
            if (!row.expiresAt().isAfter(now) || !stillValid(row, account)
                    || (repeat && !now.isBefore(row.rotatedAt().plus(PREVIOUS_ACCEPTED)))) {
                return new Outcome(null, row.id());
            }
            auth.requireHost(host, row.tenantId(), true);
            return new Outcome(repeat ? answer(account, row.id(), tokenForRepeat(row), row.expiresAt())
                    : rotate(row, account, appVersion, now), null);
        });
        if (outcome.answer() == null) {
            if (outcome.ends() != null) {
                sessions.end(outcome.ends());
                given.remove(outcome.ends());
            }
            throw sessionEnded();
        }
        return outcome.answer();
    }

    /** A new pair for the session that has just changed its user's password (UserAdminService has moved its token version on) */
    public Map<String, Object> afterPasswordChange(UUID sessionId) {
        Map<String, Object> answer = tx.execute(status -> {
            Row row = lock("id = ?", sessionId);
            Account account = row == null ? null : auth.account(row.userId()).orElse(null);
            if (row == null || row.revokedAt() != null || !stillValid(row, account)) {
                return null;
            }
            Map<String, Object> pair = rotate(row, account, null, clock.instant());
            // No 60 seconds for the token before it: a copy of it must not get the new one after the password was changed
            jdbc.update("UPDATE common.mobile_session SET previous_hash = NULL WHERE id = ?", sessionId);
            return pair;
        });
        if (answer == null) {
            throw sessionEnded();
        }
        return answer;
    }

    /** Ends the session of a refresh token. An unknown token changes nothing. */
    public void logout(String refreshToken) {
        if (refreshToken != null && !refreshToken.isBlank()) {
            sessions.endByRefreshHash(hash(refreshToken));
        }
    }

    /** The user is active, in the same tenant, and has had no reset or password change since the tokens were issued */
    private static boolean stillValid(Row row, Account account) {
        return account != null && account.active() && account.tenantId().equals(row.tenantId()) && account.tokenVersion() == row.tokenVersion();
    }

    /** Replaces the refresh token. The one it replaces is accepted a little longer. Call it with the row locked. */
    private Map<String, Object> rotate(Row row, Account account, String appVersion, Instant now) {
        String token = newToken(row.id());
        Instant expires = now.plus(LIFETIME);
        jdbc.update("UPDATE common.mobile_session SET previous_hash = refresh_hash, refresh_hash = ?, rotated_at = ?, last_used_at = ?, "
                        + "expires_at = ?, app_version = COALESCE(?, app_version) WHERE id = ?",
                hash(token), Timestamp.from(now), Timestamp.from(now), Timestamp.from(expires), clip(appVersion, MAX_VERSION), row.id());
        given.put(row.id(), new Given(token, now.plus(PREVIOUS_ACCEPTED)));
        return answer(account, row.id(), token, expires);
    }

    /**
     * The token to give for a repeated refresh: the one the first answer carried. The database has only its hash, so it comes from
     * memory. After a restart (or on another replica) it is not there: then a new token takes its place, and the old one stays
     * accepted for the rest of its 60 seconds, so losing this answer too does not end the session.
     */
    private String tokenForRepeat(Row row) {
        Given before = given.get(row.id());
        if (before != null && hash(before.token()).equals(row.refreshHash())) {
            return before.token();
        }
        String token = newToken(row.id());
        jdbc.update("UPDATE common.mobile_session SET refresh_hash = ? WHERE id = ?", hash(token), row.id());
        given.put(row.id(), new Given(token, row.rotatedAt().plus(PREVIOUS_ACCEPTED)));
        return token;
    }

    /** No refresh token stays in memory longer than a repeated refresh may ask for it */
    @Scheduled(fixedDelay = 60_000)
    void forgetGiven() {
        Instant now = clock.instant();
        given.values().removeIf(g -> !g.until().isAfter(now));
    }

    private Row lock(String where, Object... args) {
        List<Row> rows = jdbc.query("SELECT id, user_id, tenant_id, refresh_hash, rotated_at, token_version, expires_at, revoked_at "
                + "FROM common.mobile_session WHERE " + where + " FOR UPDATE", (rs, i) -> readRow(rs), args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Row readRow(ResultSet rs) throws SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class), rs.getString("tenant_id"),
                rs.getString("refresh_hash"), instant(rs.getTimestamp("rotated_at")), rs.getInt("token_version"),
                instant(rs.getTimestamp("expires_at")), instant(rs.getTimestamp("revoked_at")));
    }

    private Map<String, Object> answer(Account account, UUID sessionId, String refreshToken, Instant refreshExpires) {
        AuthService.Session session = auth.issueMobile(account, sessionId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("accessToken", session.accessToken());
        out.put("expiresAt", session.expiresAt().toString());
        out.put("refreshToken", refreshToken);
        out.put("refreshExpiresAt", refreshExpires.toString());
        out.put("user", session.user());
        return out;
    }

    /** "&lt;session id&gt;.&lt;random&gt;". The app treats it as opaque, and the whole of it is hashed. */
    private static String newToken(UUID sessionId) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return sessionId + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** The session a refresh token names, or null when it is not in our form */
    private static UUID sessionIn(String refreshToken) {
        int dot = refreshToken.indexOf('.');
        if (dot != 36) {
            return null;
        }
        try {
            return UUID.fromString(refreshToken.substring(0, dot));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** SHA-256 is enough here (no BCrypt): the token is 32 random bytes, so there is nothing to guess */
    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing", e);
        }
    }

    private static ApiException sessionEnded() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "session_ended", "Your session has ended. Sign in again.");
    }

    private static String clip(String text, int max) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String trimmed = text.trim();
        return trimmed.length() > max ? trimmed.substring(0, max) : trimmed;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
