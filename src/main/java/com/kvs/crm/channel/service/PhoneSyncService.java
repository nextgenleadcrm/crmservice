package com.kvs.crm.channel.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The one-time sync of a coexistence number's contacts and past chats (docs/plans/29-whatsapp-coexistence.md, §2). Meta allows
 * each kind once, within 24 hours of onboarding. The call is off until {@code crm.whatsapp-coexistence.sync-enabled} is set,
 * because it uses Meta's one shot: the webhooks that receive the data come in phase 2.
 *
 * A kind is claimed in the database before Meta is called, so two clicks make one call. If Meta refuses in a way it names
 * (an error body with a code), the claim is put back. If the call timed out or failed without an answer, the kind stays
 * ASKED, because Meta may have taken the request: the admin is then told the sync was requested, not that it can be asked again.
 */
@Service
public class PhoneSyncService {

    static final String AREA = "whatsapp.phone_sync";
    static final String STEP_SYNC = "smb_app_data";
    static final Duration WINDOW = Duration.ofHours(24);
    static final List<String> KINDS = List.of("CONTACTS", "HISTORY");

    public record Kinds(boolean contacts, boolean history) {
    }

    public record KindState(String kind, String state, String requestId, Integer progress, Instant askedAt, Instant doneAt,
                            String lastErrorMessage) {
    }

    public record SyncView(String phoneNumberId, boolean enabled, Instant windowEndsAt, List<KindState> kinds) {
    }

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final MetaGraph graph;
    private final LeadAccess access;
    private final SettingsRateLimiter limiter;
    private final ObjectMapper json;
    private final Clock clock;
    private final boolean enabled;

    public PhoneSyncService(JdbcTemplate jdbc, SecretCipher cipher, MetaGraph graph, LeadAccess access, SettingsRateLimiter limiter,
                            ObjectMapper json, Clock clock,
                            @Value("${crm.whatsapp-coexistence.sync-enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.graph = graph;
        this.access = access;
        this.limiter = limiter;
        this.json = json;
        this.clock = clock;
        this.enabled = enabled;
    }

    /** Where the admin sees each kind's state and the 24-hour window. Read only. */
    public SyncView view(UserRef caller, String phoneNumberId) {
        access.requireAdmin(caller);
        Config config = config(phoneNumberId);
        return new SyncView(phoneNumberId, enabled, windowEnd(config), states(phoneNumberId));
    }

    /** Asks Meta for the chosen kinds, once each. */
    public SyncView request(UserRef caller, String phoneNumberId, Kinds kinds) {
        access.requireAdmin(caller);
        limiter.check(caller.id());
        if (!enabled) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "sync_disabled",
                    "Bringing in contacts and chats is not turned on on this server yet.");
        }
        Config config = config(phoneNumberId);
        if (!config.coexistence()) {
            throw ApiException.conflict("not_coexistence", "This number is not kept on the WhatsApp Business app, so there is nothing to bring in.");
        }
        List<String> wanted = new ArrayList<>();
        if (kinds.contacts()) {
            wanted.add("CONTACTS");
        }
        if (kinds.history()) {
            wanted.add("HISTORY");
        }
        if (wanted.isEmpty()) {
            throw ApiException.badRequest("nothing_chosen", "Choose contacts, chats, or both.");
        }
        Instant now = clock.instant();
        Instant end = windowEnd(config);
        if (end == null || !now.isBefore(end)) {
            throw ApiException.conflict("sync_window_closed", "More than 24 hours have passed since this number was connected. "
                    + "Disconnect it in the WhatsApp Business app, then connect it again.");
        }
        for (String kind : wanted) {
            ensureRow(phoneNumberId, kind);
            String state = stateOf(phoneNumberId, kind);
            if (!"NOT_ASKED".equals(state)) {
                throw ApiException.conflict("sync_already_requested", "The " + kind.toLowerCase() + " were already asked for "
                        + "(" + state.toLowerCase() + ").");
            }
            if (!claim(phoneNumberId, kind, caller, now)) {
                throw ApiException.conflict("sync_already_requested", "The " + kind.toLowerCase() + " were just asked for.");
            }
            askMeta(phoneNumberId, kind, config, caller, now);
        }
        audit(caller, "sync_requested", String.join(",", wanted));
        return view(caller, phoneNumberId);
    }

    private void askMeta(String phoneNumberId, String kind, Config config, UserRef caller, Instant now) {
        String syncType = "CONTACTS".equals(kind) ? "smb_app_state_sync" : "history";
        try {
            String requestId = graph.smbAppData(STEP_SYNC, cipher.decrypt(config.accessTokenEnc()), phoneNumberId, syncType);
            jdbc.update("UPDATE phone_sync SET request_id = ?, last_error = NULL WHERE phone_number_id = ? AND kind = ?",
                    requestId, phoneNumberId, kind);
        } catch (MetaCallException e) {
            // A named refusal means Meta did not take the request: the claim is put back. No answer: keep ASKED, Meta may have it.
            boolean refused = e.error() != null && e.error().code() != null;
            jdbc.update("UPDATE phone_sync SET state = ?, last_error = CAST(? AS jsonb) WHERE phone_number_id = ? AND kind = ?",
                    refused ? "NOT_ASKED" : "ASKED", toJson(e.error()), phoneNumberId, kind);
            audit(caller, "sync_" + kind.toLowerCase(), refused ? "meta_refused" : "no_answer");
        }
    }

    private List<KindState> states(String phoneNumberId) {
        List<KindState> out = new ArrayList<>();
        for (String kind : KINDS) {
            ensureRow(phoneNumberId, kind);
            out.add(jdbc.queryForObject("SELECT kind, state, request_id, progress, asked_at, done_at, last_error->>'message' AS msg "
                            + "FROM phone_sync WHERE phone_number_id = ? AND kind = ?",
                    (rs, i) -> new KindState(rs.getString("kind"), rs.getString("state"), rs.getString("request_id"),
                            rs.getObject("progress") == null ? null : rs.getInt("progress"),
                            instant(rs.getTimestamp("asked_at")), instant(rs.getTimestamp("done_at")), rs.getString("msg")),
                    phoneNumberId, kind));
        }
        return out;
    }

    private void ensureRow(String phoneNumberId, String kind) {
        jdbc.update("INSERT INTO phone_sync (phone_number_id, kind) VALUES (?, ?) ON CONFLICT DO NOTHING", phoneNumberId, kind);
    }

    private String stateOf(String phoneNumberId, String kind) {
        return jdbc.queryForObject("SELECT state FROM phone_sync WHERE phone_number_id = ? AND kind = ?", String.class, phoneNumberId, kind);
    }

    private boolean claim(String phoneNumberId, String kind, UserRef caller, Instant now) {
        return jdbc.update("UPDATE phone_sync SET state = 'ASKED', asked_by = ?, asked_at = ? "
                + "WHERE phone_number_id = ? AND kind = ? AND state = 'NOT_ASKED'", caller.id(), ts(now), phoneNumberId, kind) == 1;
    }

    private Config config(String phoneNumberId) {
        List<Config> rows = jdbc.query("SELECT coexistence, onboarded_at, access_token_enc FROM whatsapp_config WHERE phone_number_id = ?",
                (rs, i) -> new Config(rs.getBoolean("coexistence"), instant(rs.getTimestamp("onboarded_at")),
                        rs.getString("access_token_enc")), phoneNumberId);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "number_not_found", "No WhatsApp number with that ID is connected.");
        }
        return rows.get(0);
    }

    private static Instant windowEnd(Config config) {
        return config.onboardedAt() == null ? null : config.onboardedAt().plus(WINDOW);
    }

    private void audit(UserRef caller, String action, String outcome) {
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, ?, ?::text[], ?, ?)",
                AREA, action, "{}", outcome, caller.id());
    }

    private String toJson(Object value) {
        try {
            return value == null ? null : json.writeValueAsString(value);
        } catch (Exception e) {
            return null;
        }
    }

    private static Timestamp ts(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private record Config(boolean coexistence, Instant onboardedAt, String accessTokenEnc) {
    }
}
