package com.kvs.crm.channel.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.MetaGraph.NumberInfo;
import com.kvs.crm.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The tenant's WhatsApp business numbers (docs/plans/10-multiple-numbers.md). A number belongs to the tenant, not to a
 * branch, and the tenant has one default number. The access token is stored encrypted and never returned. Admins manage
 * the numbers; managers see a status line, with no ids and no tokens.
 */
@Service
public class WhatsAppNumberService {

    static final String PROVIDER = "WHATSAPP";
    static final String AREA = "whatsapp.number";
    /** The most numbers a tenant may have when its tenant_setting row {@link #LIMIT_SETTING} is not saved (see {@link #numberLimit()}) */
    public static final int DEFAULT_LIMIT = 15;
    static final String LIMIT_SETTING = "whatsapp_number_limit";
    private static final Pattern DIGITS = Pattern.compile("^[0-9]{5,20}$");
    private static final Pattern PIN = Pattern.compile("^[0-9]{6}$");

    /**
     * What an admin sends. The label is optional. toString never shows the token or the PIN.
     */
    public record NumberRequest(String phoneNumberId, String wabaId, String accessToken, String pin, String label) {

        public NumberRequest(String phoneNumberId, String wabaId, String accessToken, String pin) {
            this(phoneNumberId, wabaId, accessToken, pin, null);
        }

        @Override
        public String toString() {
            return "NumberRequest[phoneNumberId=" + phoneNumberId + ", wabaId=" + wabaId + ", accessToken=***, pin=***, label=" + label + "]";
        }
    }

    /** What the admin page shows for one number. No token, only whether one is saved. */
    public record NumberView(String phoneNumberId, String wabaId, boolean accessTokenSet, String displayPhone,
                             String verifiedName, Instant registeredAt, Instant subscribedAppsAt, Instant lastCheckAt,
                             Boolean lastCheckOk, MetaError lastError, Instant updatedAt, String updatedBy,
                             String label, boolean isDefault, String metaApp, String tokenSource, Instant tokenExpiresAt,
                             Instant disconnectedAt, String disconnectReason, String businessId,
                             boolean coexistence, String answersFirst, boolean tokenUnreadable) {
    }

    /** One number as a manager sees it: no ids and no tokens. */
    public record NumberStatus(String label, String displayPhone,
                               boolean isDefault, boolean connected, Instant lastCheckAt, String lastErrorMessage) {
    }

    /**
     * What managers see: whether the numbers work and when Meta last sent us something. No ids and no tokens. Connected
     * means every number the manager sees is working; the rest describe the first of them.
     */
    public record StatusView(boolean connected, String displayPhone, String verifiedName, boolean registered,
                             boolean subscribed, Instant lastCheckAt, Boolean lastCheckOk, String lastErrorMessage,
                             Instant lastEventAt, boolean reconnectNeeded, List<NumberStatus> numbers) {
    }

    private record Row(String phoneNumberId, String wabaId, String accessTokenEnc, String displayPhone,
                       String verifiedName, Instant registeredAt, Instant subscribedAt, Instant lastCheckAt,
                       Boolean lastCheckOk, MetaError lastError, Instant updatedAt, String updatedBy,
                       String label, boolean isDefault, String metaApp, String tokenSource, Instant tokenExpiresAt,
                       Instant disconnectedAt, String disconnectReason, String businessId,
                       boolean coexistence, String answersFirst) {
    }

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final ChannelSettings settings;
    private final MetaGraph graph;
    private final LeadAccess access;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;
    private final MetaPlatformApp platform;
    private final IntegrationAlerts alerts;

    public WhatsAppNumberService(JdbcTemplate jdbc, SecretCipher cipher, ChannelSettings settings, MetaGraph graph,
                                 LeadAccess access, TransactionTemplate tx, ObjectMapper json, Clock clock,
                                 MetaPlatformApp platform, IntegrationAlerts alerts) {
        this.platform = platform;
        this.alerts = alerts;
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.settings = settings;
        this.graph = graph;
        this.access = access;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
    }

    /**
     * Adds a number, or updates a number already saved (its token, WABA, PIN or label). Checked with Meta first: the token
     * must work for the number, and the number must belong to the WhatsApp Business Account given. A failed registration
     * or subscription still saves the number, and the page shows what failed. A failed check saves nothing.
     */
    public NumberView save(UserRef caller, NumberRequest request) {
        access.requireAdmin(caller);
        String pnid = trimToNull(request.phoneNumberId());
        String waba = trimToNull(request.wabaId());
        String token = trimToNull(request.accessToken());
        String pin = trimToNull(request.pin());
        String label = trimToNull(request.label());
        if (pnid == null || !DIGITS.matcher(pnid).matches()) {
            throw ApiException.badRequest("phone_number_id_not_numeric", "The Phone Number ID is digits only. Copy it from Meta, WhatsApp, API Setup.");
        }
        if (waba == null || !DIGITS.matcher(waba).matches()) {
            throw ApiException.badRequest("waba_id_not_numeric", "The WhatsApp Business Account ID is digits only.");
        }
        if (token != null && token.length() < 20) {
            throw ApiException.badRequest("access_token_required", "Paste the permanent access token. It is checked with Meta before it is saved.");
        }
        if (pin != null && !PIN.matcher(pin).matches()) {
            throw ApiException.badRequest("pin_not_six_digits", "The two-step PIN is six digits. Leave it blank if the number has none.");
        }
        requireCipher();
        String tenant = tenant();
        String owner = ownerOf(pnid);
        if (owner != null && !owner.equals(tenant)) {
            throw ApiException.conflict("number_owned_elsewhere", "This number is already connected to another account.");
        }
        if (MetaAppKind.PLATFORM.equals(metaAppOf(pnid))) {
            throw ApiException.conflict("number_connected_via_meta", "This number is connected through Meta's sign-up. Use Reconnect on the number instead of typing a token.");
        }
        // One WhatsApp Business Account belongs to one tenant: Meta's template status webhook names only the account
        Integer wabaElsewhere = jdbc.queryForObject("SELECT count(*) FROM common.channel_number WHERE provider = ? AND waba_id = ? AND tenant_id <> ?",
                Integer.class, PROVIDER, waba, tenant);
        if (wabaElsewhere != null && wabaElsewhere > 0) {
            throw ApiException.conflict("waba_owned_elsewhere", "This WhatsApp Business Account is already connected to another account.");
        }

        Optional<Row> existing = find(pnid);
        if (existing.isEmpty() && countNumbers() >= numberLimit()) {
            throw ApiException.conflict("too_many_numbers", "This account already has the most WhatsApp numbers it can have.");
        }
        // Editing a saved number without a new token keeps the saved one; it is still checked with Meta.
        boolean newToken = token != null;
        if (!newToken) {
            if (existing.isEmpty()) {
                throw ApiException.badRequest("access_token_required", "Paste the permanent access token. It is checked with Meta before it is saved.");
            }
            token = readToken(existing.get());
        }

        // 1. The token must work for this number.
        NumberInfo info = graph.number("verify_number", token, pnid);
        // 2. The number must belong to the WhatsApp Business Account the admin gave.
        Set<String> wabaNumbers = graph.wabaNumberIds("waba_phone_numbers", token, waba);
        if (!wabaNumbers.contains(pnid)) {
            throw ApiException.badRequest("number_not_in_waba", "This number is not in that WhatsApp Business Account. Check both IDs.");
        }

        Instant now = clock.instant();
        Instant registeredAt = existing.map(Row::registeredAt).orElse(null);
        MetaError failure = null;
        List<String> fields = new ArrayList<>(List.of("phone_number_id", "waba_id"));
        if (newToken) {
            fields.add("access_token");
        }
        if (label != null) {
            fields.add("label");
        }

        // 3. Registration needs the two-step PIN, which is used once and never stored (as in crm_webapp).
        if (pin != null && coexistenceOf(pnid)) {
            // A number kept on the WhatsApp Business app is never registered: that would take it off the phone (plan 29).
            throw ApiException.conflict("coexistence_no_register", "This number is on the WhatsApp Business app. "
                    + "Registering it would take it off the phone, so it is not done.");
        }
        if (pin != null) {
            fields.add("registration");
            try {
                graph.register("register", token, pnid, pin);
                registeredAt = now;
            } catch (MetaCallException e) {
                failure = e.error();
            }
        }
        // 4. Subscribe the account to our app, so Meta sends this number's messages to us.
        Instant subscribedAt = null;
        try {
            graph.subscribe("subscribed_apps", token, waba);
            subscribedAt = now;
        } catch (MetaCallException e) {
            if (failure == null) {
                failure = e.error();
            }
        }

        // 5. Save everything in one transaction, after the Meta calls.
        final MetaError saved = failure;
        final Instant registered = registeredAt;
        final Instant subscribed = subscribedAt;
        final String encrypted = cipher.encrypt(token);
        final String newLabel = label != null ? label : existing.map(Row::label).orElse(null);
        final boolean makeDefault = existing.map(Row::isDefault).orElse(countDefaults() == 0);
        tx.executeWithoutResult(status -> {
            // The number carries its WABA, so a template status webhook (which names only the WABA) can be routed to this tenant
            jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id, label, waba_id) VALUES (?, ?, ?, ?, ?) "
                    + "ON CONFLICT (provider, external_id) DO UPDATE SET label = EXCLUDED.label, waba_id = EXCLUDED.waba_id",
                    PROVIDER, pnid, tenant, info.verifiedName(), waba);
            jdbc.update("INSERT INTO whatsapp_config (phone_number_id, label, is_default, waba_id, access_token_enc, display_phone, "
                            + "verified_name, registered_at, subscribed_apps_at, last_check_at, last_check_ok, last_error, updated_by, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?) "
                            + "ON CONFLICT (phone_number_id) DO UPDATE SET waba_id = EXCLUDED.waba_id, label = EXCLUDED.label, "
                            + "is_default = EXCLUDED.is_default, access_token_enc = EXCLUDED.access_token_enc, "
                            + "display_phone = EXCLUDED.display_phone, verified_name = EXCLUDED.verified_name, "
                            + "registered_at = EXCLUDED.registered_at, subscribed_apps_at = EXCLUDED.subscribed_apps_at, "
                            + "last_check_at = EXCLUDED.last_check_at, last_check_ok = EXCLUDED.last_check_ok, "
                            + "last_error = EXCLUDED.last_error, updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
                    pnid, newLabel, makeDefault, waba, encrypted, info.displayPhone(), info.verifiedName(), ts(registered),
                    ts(subscribed), ts(now), saved == null, errorJson(saved), caller.id(), ts(now));
            // A first connection gets the password-recovery draft (a reconnect keeps what the tenant has)
            PasswordRecoveryTemplate.seedDraft(jdbc, json, tenant, waba, caller.id(), now);
            audit(caller, "saved", fields, saved == null ? "ok" : "saved_with_meta_error");
        });
        return view(find(pnid).orElseThrow());
    }

    /** Re-checks one saved number and its subscription with Meta, and records the result. */
    public NumberView test(UserRef caller, String phoneNumberId) {
        access.requireAdmin(caller);
        Row row = find(phoneNumberId).orElseThrow(() -> notFound("No WhatsApp number with that ID is connected."));
        MetaError error = null;
        NumberInfo info = null;
        String token = readToken(row);
        // An Embedded Signup token is checked first, as the daily check does (plan 23, §4): one Meta call tells us if it is still ours
        if (MetaAppKind.EMBEDDED.equals(row.tokenSource()) && platform.enabled()) {
            try {
                if (!WhatsAppTokenCheck.usable(graph.debugToken(WhatsAppTokenCheck.STEP_DEBUG, platform.appId(),
                        platform.appSecret(), token), platform.appId())) {
                    markTokenUnusable(caller, row);
                    error = new MetaError("token_check", null, null, null,
                            "Meta no longer accepts this number's access. Reconnect it with Connect with Meta.");
                }
            } catch (MetaCallException e) {
                error = e.error();
            }
        }
        if (error == null) {
            try {
                info = graph.number("verify_number", token, row.phoneNumberId());
            } catch (MetaCallException e) {
                error = e.error();
            }
        }
        String appId = MetaAppKind.PLATFORM.equals(row.metaApp()) ? platform.appId() : settings.appState().appId();
        if (error == null && appId != null && !appId.isEmpty()) {
            try {
                if (!graph.subscribedAppIds("subscription", token, row.wabaId()).contains(appId)) {
                    error = new MetaError("subscription", null, null, null,
                            "Meta does not send this number's messages to our app. Save the number again to subscribe it.");
                }
            } catch (MetaCallException e) {
                error = e.error();
            }
        }
        final MetaError result = error;
        final NumberInfo found = info;
        Instant now = clock.instant();
        tx.executeWithoutResult(status -> {
            jdbc.update("UPDATE whatsapp_config SET last_check_at = ?, last_check_ok = ?, last_error = CAST(? AS jsonb), "
                            + "display_phone = COALESCE(?, display_phone), verified_name = COALESCE(?, verified_name) "
                            + "WHERE phone_number_id = ?",
                    ts(now), result == null, errorJson(result), found == null ? null : found.displayPhone(),
                    found == null ? null : found.verifiedName(), row.phoneNumberId());
            audit(caller, "tested", List.of(), result == null ? "ok" : "meta_error");
        });
        return view(find(row.phoneNumberId()).orElseThrow());
    }

    /** Marks an EMBEDDED number disconnected because Meta no longer accepts its token, and asks for Reconnect. */
    private void markTokenUnusable(UserRef caller, Row row) {
        Instant now = clock.instant();
        tx.executeWithoutResult(status -> {
            jdbc.update("UPDATE whatsapp_config SET token_checked_at = ?, disconnected_at = ?, disconnect_reason = 'token_invalid' "
                    + "WHERE phone_number_id = ?", ts(now), ts(now), row.phoneNumberId());
            audit(caller, "tested", List.of(), "token_invalid");
        });
        String name = row.label() != null && !row.label().isBlank() ? row.label()
                : row.displayPhone() != null ? row.displayPhone() : row.phoneNumberId();
        alerts.raise(tenant(), "WhatsApp access for " + name + " stopped working. Reconnect it in Settings.");
    }

    /** Tests the tenant's default number (the single-number Settings page). */
    public NumberView test(UserRef caller) {
        access.requireAdmin(caller);
        Row row = currentRow().orElseThrow(() -> ApiException.badRequest("no_number", "No WhatsApp number is connected yet."));
        return test(caller, row.phoneNumberId());
    }

    /** Who answers a number's first messages: Lead Desk (the bot and flows) or the phone app (plan 29, §5). PHONE_APP needs coexistence. */
    public Map<String, String> setAnswersFirst(UserRef caller, String phoneNumberId, String answersFirst) {
        access.requireAdmin(caller);
        String mode = answersFirst == null ? "" : answersFirst.trim();
        if (!"LEAD_DESK".equals(mode) && !"PHONE_APP".equals(mode)) {
            throw ApiException.badRequest("answers_first_unknown", "Choose LEAD_DESK or PHONE_APP.");
        }
        Row row = find(phoneNumberId).orElseThrow(() -> notFound("No WhatsApp number with that ID is connected."));
        if ("PHONE_APP".equals(mode) && !coexistenceOf(row.phoneNumberId())) {
            throw ApiException.conflict("not_coexistence", "Only a number that also runs in the WhatsApp Business app can answer on the phone.");
        }
        jdbc.update("UPDATE whatsapp_config SET answers_first = ? WHERE phone_number_id = ?", mode, row.phoneNumberId());
        audit(caller, "answers_first", List.of(), "ok");
        return Map.of("phoneNumberId", row.phoneNumberId(), "answersFirst", mode);
    }

    /** Makes a number the tenant's default: the one replies and templates use when a conversation has no number of its own. */
    public NumberView makeDefault(UserRef caller, String phoneNumberId) {
        access.requireAdmin(caller);
        Row row = find(phoneNumberId).orElseThrow(() -> notFound("No WhatsApp number with that ID is connected."));
        tx.executeWithoutResult(status -> {
            jdbc.update("UPDATE whatsapp_config SET is_default = false WHERE is_default");
            jdbc.update("UPDATE whatsapp_config SET is_default = true WHERE phone_number_id = ?", row.phoneNumberId());
            audit(caller, "made_default", List.of(), "ok");
        });
        return view(find(row.phoneNumberId()).orElseThrow());
    }

    /**
     * Removes one number. Messages from it stop arriving here, and the conversations that used it fall back to the tenant's
     * default. The default can't go while other numbers exist.
     */
    public void remove(UserRef caller, String phoneNumberId) {
        access.requireAdmin(caller);
        Row row = find(phoneNumberId).orElseThrow(() -> notFound("No WhatsApp number with that ID is connected."));
        if (row.isDefault() && countNumbers() > 1) {
            throw ApiException.conflict("default_number_in_use", "Make another number the default before you remove this one.");
        }
        String tenant = tenant();
        // Meta keeps sending the WABA's events to our app until it is unsubscribed. A failure here still removes the number.
        String outcome = "ok";
        if (MetaAppKind.EMBEDDED.equals(row.tokenSource()) && countOtherNumbersOnWaba(row) == 0) {
            try {
                graph.unsubscribe("subscribed_apps", readToken(row), row.wabaId());
            } catch (MetaCallException | ApiException e) {
                outcome = "unsubscribe_failed";
            }
        }
        final String result = outcome;
        tx.executeWithoutResult(status -> {
            removeRow(row.phoneNumberId(), tenant);
            audit(caller, "removed", List.of(), result);
        });
    }

    /** Removes every number of the tenant (the single-number Settings page's Reset). */
    public void reset(UserRef caller) {
        access.requireAdmin(caller);
        String tenant = tenant();
        tx.executeWithoutResult(status -> {
            for (String old : jdbc.queryForList("SELECT phone_number_id FROM whatsapp_config", String.class)) {
                removeRow(old, tenant);
            }
            audit(caller, "reset", List.of(), "ok");
        });
    }

    /** Every number of the tenant, with the default first. */
    public List<NumberView> list(UserRef caller) {
        access.requireAdmin(caller);
        return rows("").stream().map(this::view).toList();
    }

    /** One number's view, for the Embedded Signup service after it saves. Admin checks are its callers' job. */
    public NumberView viewOf(String phoneNumberId) {
        return find(phoneNumberId).map(this::view).orElseThrow(() -> notFound("No WhatsApp number with that ID is connected."));
    }

    /** The single-number view: the default number, or the first number saved. Null when none is saved. */
    public NumberView view(UserRef caller) {
        access.requireAdmin(caller);
        return currentRow().map(this::view).orElse(null);
    }

    /** The manager's view of every number of the tenant: no ids and no tokens. */
    public StatusView status(UserRef caller) {
        access.requireManager(caller);
        Instant lastEvent = lastEventAt();
        List<Row> visible = rows("");
        if (visible.isEmpty()) {
            return new StatusView(false, null, null, false, false, null, null, null, lastEvent, false, List.of());
        }
        List<NumberStatus> numbers = visible.stream().map(r -> new NumberStatus(r.label(),
                r.displayPhone(), r.isDefault(), Boolean.TRUE.equals(r.lastCheckOk()), r.lastCheckAt(),
                r.lastError() == null ? null : r.lastError().message())).toList();
        Row first = visible.get(0);
        // a number Meta has disconnected (plan 23, §7) is never connected, whatever its last check said
        boolean reconnect = visible.stream().anyMatch(r -> r.disconnectedAt() != null);
        boolean all = !reconnect && visible.stream().allMatch(r -> Boolean.TRUE.equals(r.lastCheckOk()));
        return new StatusView(all, first.displayPhone(), first.verifiedName(), first.registeredAt() != null,
                first.subscribedAt() != null, first.lastCheckAt(), first.lastCheckOk(),
                first.lastError() == null ? null : first.lastError().message(), lastEvent, reconnect, numbers);
    }

    /** When Meta last sent this tenant a WhatsApp event. Called only after an admin or manager check. */
    public Instant lastEventAt() {
        Timestamp last = jdbc.queryForObject("SELECT max(received_at) FROM webhook_event WHERE source = 'WHATSAPP'", Timestamp.class);
        return last == null ? null : last.toInstant();
    }

    // ------------------------------------------------------------------ helpers

    private static ApiException notFound(String message) {
        return new ApiException(HttpStatus.NOT_FOUND, "number_not_found", message);
    }

    private int countNumbers() {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM whatsapp_config", Integer.class);
        return n == null ? 0 : n;
    }

    /**
     * The most WhatsApp numbers this tenant may have: the whole number in its tenant_setting row whatsapp_number_limit, read on
     * each save so a change takes effect at once. With no row, or a value that is not a whole number of 1 or more, it is
     * {@link #DEFAULT_LIMIT}. Set per tenant in the tenant's own database (no screen yet).
     */
    public int numberLimit() {
        List<String> rows = jdbc.query("SELECT value FROM tenant_setting WHERE name = ?", (rs, i) -> rs.getString(1), LIMIT_SETTING);
        if (rows.isEmpty()) {
            return DEFAULT_LIMIT;
        }
        try {
            int n = Integer.parseInt(rows.get(0).trim());
            return n >= 1 ? n : DEFAULT_LIMIT;
        } catch (NumberFormatException e) {
            return DEFAULT_LIMIT;
        }
    }

    private int countDefaults() {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM whatsapp_config WHERE is_default", Integer.class);
        return n == null ? 0 : n;
    }

    /** Deletes one number and frees everything that pointed at it. Runs inside a transaction. */
    private void removeRow(String phoneNumberId, String tenant) {
        jdbc.update("UPDATE conversations SET phone_number_id = NULL WHERE phone_number_id = ?", phoneNumberId);
        jdbc.update("DELETE FROM whatsapp_config WHERE phone_number_id = ?", phoneNumberId);
        releaseNumber(phoneNumberId, tenant);
    }

    private Optional<Row> find(String phoneNumberId) {
        return rows("WHERE c.phone_number_id = ?", phoneNumberId).stream().findFirst();
    }

    private Optional<Row> currentRow() {
        return rows("").stream().findFirst();
    }

    /** The numbers, default first. Values only ever go in as bound parameters. */
    private List<Row> rows(String where, Object... args) {
        return jdbc.query("SELECT c.phone_number_id, c.waba_id, c.access_token_enc, c.display_phone, c.verified_name, "
                        + "c.registered_at, c.subscribed_apps_at, c.last_check_at, c.last_check_ok, c.last_error::text AS last_error, "
                        + "c.updated_at, u.name AS updated_by, c.label, c.is_default, "
                        + "(SELECT n.meta_app FROM common.channel_number n WHERE n.provider = 'WHATSAPP' AND n.external_id = c.phone_number_id) AS meta_app, "
                        + "c.token_source, c.token_expires_at, c.disconnected_at, c.disconnect_reason, c.business_id, "
                        + "c.coexistence, c.answers_first "
                        + "FROM whatsapp_config c "
                        + "LEFT JOIN common.users u ON u.id = c.updated_by "
                        + where + " ORDER BY c.is_default DESC, c.updated_at DESC",
                (rs, i) -> row(rs), args);
    }

    private Row row(ResultSet rs) throws SQLException {
        String error = rs.getString("last_error");
        return new Row(rs.getString("phone_number_id"), rs.getString("waba_id"), rs.getString("access_token_enc"),
                rs.getString("display_phone"), rs.getString("verified_name"),
                instant(rs, "registered_at"), instant(rs, "subscribed_apps_at"), instant(rs, "last_check_at"),
                (Boolean) rs.getObject("last_check_ok"), error == null ? null : parseError(error),
                instant(rs, "updated_at"), rs.getString("updated_by"),
                rs.getString("label"), rs.getBoolean("is_default"),
                rs.getString("meta_app"), rs.getString("token_source"), instant(rs, "token_expires_at"),
                instant(rs, "disconnected_at"), rs.getString("disconnect_reason"), rs.getString("business_id"),
                rs.getBoolean("coexistence"), rs.getString("answers_first"));
    }

    private NumberView view(Row r) {
        return new NumberView(r.phoneNumberId(), r.wabaId(), r.accessTokenEnc() != null, r.displayPhone(), r.verifiedName(),
                r.registeredAt(), r.subscribedAt(), r.lastCheckAt(), r.lastCheckOk(), r.lastError(), r.updatedAt(), r.updatedBy(),
                r.label(), r.isDefault(), r.metaApp(), r.tokenSource(), r.tokenExpiresAt(), r.disconnectedAt(),
                r.disconnectReason(), r.businessId(), r.coexistence(), r.answersFirst(), tokenUnreadable(r));
    }

    /** True when a token is saved but can't be decrypted (CRM_ENCRYPTION_KEY changed). Never returns the token. */
    private boolean tokenUnreadable(Row r) {
        if (r.accessTokenEnc() == null || !cipher.ready()) {
            return false;
        }
        try {
            cipher.decrypt(r.accessTokenEnc());
            return false;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private String readToken(Row row) {
        try {
            return cipher.decrypt(row.accessTokenEnc());
        } catch (RuntimeException e) {
            throw ApiException.badRequest("access_token_unreadable",
                    "The saved access token can't be read. Check CRM_ENCRYPTION_KEY, then save the number again.");
        }
    }

    /** How a number reaches us: PLATFORM (Embedded Signup) or TENANT (typed in). Null when the number is not saved. */
    String metaAppOf(String phoneNumberId) {
        List<String> kinds = jdbc.queryForList(
                "SELECT meta_app FROM common.channel_number WHERE provider = ? AND external_id = ?", String.class, PROVIDER, phoneNumberId);
        return kinds.isEmpty() ? null : kinds.get(0);
    }

    /** The other numbers of this tenant that use the same WABA. */
    private int countOtherNumbersOnWaba(Row row) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM whatsapp_config WHERE waba_id = ? AND phone_number_id <> ?",
                Integer.class, row.wabaId(), row.phoneNumberId());
        return n == null ? 0 : n;
    }

    private String ownerOf(String phoneNumberId) {
        List<String> owners = jdbc.queryForList(
                "SELECT tenant_id FROM common.channel_number WHERE provider = ? AND external_id = ?", String.class, PROVIDER, phoneNumberId);
        return owners.isEmpty() ? null : owners.get(0);
    }

    private void releaseNumber(String phoneNumberId, String tenant) {
        jdbc.update("DELETE FROM common.channel_number WHERE provider = ? AND external_id = ? AND tenant_id = ?",
                PROVIDER, phoneNumberId, tenant);
    }

    private void audit(UserRef caller, String action, List<String> fields, String outcome) {
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, ?, ?::text[], ?, ?)",
                AREA, action, "{" + String.join(",", fields) + "}", outcome, caller.id());
    }

    private void requireCipher() {
        if (!cipher.ready()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "encryption_not_configured",
                    "The server has no encryption key (CRM_ENCRYPTION_KEY), so the number can't be saved.");
        }
    }

    private String errorJson(MetaError error) {
        if (error == null) {
            return null;
        }
        try {
            return json.writeValueAsString(error);
        } catch (Exception e) {
            return null;
        }
    }

    private MetaError parseError(String text) {
        try {
            return json.readValue(text, MetaError.class);
        } catch (Exception e) {
            return new MetaError("unknown", null, null, null, "The last check failed, and its details could not be read.");
        }
    }

    private static Timestamp ts(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** Whether the number was connected to stay on the WhatsApp Business app (plan 29). False for an unknown number. */
    private boolean coexistenceOf(String phoneNumberId) {
        return jdbc.query("SELECT coexistence FROM whatsapp_config WHERE phone_number_id = ?",
                        (rs, i) -> rs.getBoolean("coexistence"), phoneNumberId)
                .stream().findFirst().orElse(false);
    }
}
