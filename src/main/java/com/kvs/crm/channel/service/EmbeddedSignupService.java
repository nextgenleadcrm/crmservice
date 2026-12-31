package com.kvs.crm.channel.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.MetaGraph.NumberInfo;
import com.kvs.crm.channel.service.WhatsAppNumberService.NumberView;
import com.kvs.crm.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Connects a WhatsApp number through the platform's Meta app (docs/plans/23-whatsapp-embedded-signup.md, §2 and §4). The admin's
 * browser runs Meta's pop-up; this service takes the code it returns, checks it with Meta, and saves the number. Nothing a browser
 * says is trusted: the state must be one this service handed to this admin, and Meta's debug_token decides which WABA the token
 * reaches. Meta calls are made before any database transaction; a failed check saves nothing.
 */
@Service
public class EmbeddedSignupService {

    static final String AREA = "whatsapp.embedded";
    static final Duration SESSION_TTL = Duration.ofMinutes(10);
    static final List<String> PERMISSIONS = List.of("whatsapp_business_management", "whatsapp_business_messaging");
    static final String STEP_EXCHANGE = "exchange_code";
    static final String STEP_DEBUG = "debug_token";
    static final String STEP_NUMBER = "verify_number";
    static final String STEP_WABA = "waba_phone_numbers";
    static final String STEP_SUBSCRIBE = "subscribed_apps";
    static final String STEP_REGISTER = "register";
    static final String MODE_STANDARD = "STANDARD";
    static final String MODE_COEXISTENCE = "COEXISTENCE";

    private static final String PROVIDER = WhatsAppNumberService.PROVIDER;
    private static final Pattern DIGITS = Pattern.compile("^[0-9]{5,20}$");
    private static final Pattern PIN = Pattern.compile("^[0-9]{6}$");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int TEXT_MAX = 300;

    /** What the Connect button needs. Nothing secret: the App ID and the Login configuration ID are public by design. */
    public record Status(boolean enabled, String appId, String configId, String graphVersion) {
    }

    /**
     * A new sign-up, returned once. The state is never stored (only its hash is), so the response is the only place it exists.
     * toString hides it.
     */
    public record Session(UUID id, String state, String appId, String configId, String graphVersion, Instant expiresAt, String mode) {
        @Override
        public String toString() {
            return "Session[id=" + id + ", state=***, appId=" + appId + ", expiresAt=" + expiresAt + ", mode=" + mode + "]";
        }
    }

    private record SessionRow(UUID id, UUID createdBy, Instant expiresAt, Instant usedAt, String mode) {
    }

    private record Existing(Instant registeredAt, Instant subscribedAt) {
    }

    private record Config(String wabaId, String tokenSource, String accessTokenEnc, boolean coexistence) {
    }

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final MetaGraph graph;
    private final MetaPlatformApp platform;
    private final WhatsAppApiProperties api;
    private final LeadAccess access;
    private final WhatsAppNumberService numbers;
    private final SettingsRateLimiter limiter;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;

    public EmbeddedSignupService(JdbcTemplate jdbc, SecretCipher cipher, MetaGraph graph, MetaPlatformApp platform,
                                 WhatsAppApiProperties api, LeadAccess access, WhatsAppNumberService numbers,
                                 SettingsRateLimiter limiter, TransactionTemplate tx, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.graph = graph;
        this.platform = platform;
        this.api = api;
        this.access = access;
        this.numbers = numbers;
        this.limiter = limiter;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
    }

    /** Whether the Connect button can work: the platform app is set up and numbers can be encrypted. */
    public boolean enabled() {
        return platform.enabled() && cipher.ready();
    }

    public Status status(UserRef caller) {
        access.requireAdmin(caller);
        return new Status(enabled(), platform.appId(), platform.configId(), api.graphVersion());
    }

    /** Starts one standard sign-up (the number is not on the WhatsApp Business app). */
    public Session start(UserRef caller) {
        return start(caller, MODE_STANDARD);
    }

    /**
     * Starts one sign-up: a fresh state for this admin, valid for 10 minutes and for one use. The mode is stored on the row, so
     * complete reads it from there and never from the browser (plan 29, §2). MODE_STANDARD or MODE_COEXISTENCE.
     */
    public Session start(UserRef caller, String modeIn) {
        access.requireAdmin(caller);
        limiter.check(caller.id());
        requireEnabled();
        String mode = modeIn == null || modeIn.isBlank() ? MODE_STANDARD : modeIn.trim();
        if (!MODE_STANDARD.equals(mode) && !MODE_COEXISTENCE.equals(mode)) {
            throw ApiException.badRequest("mode_unknown", "The sign-up mode is STANDARD or COEXISTENCE.");
        }
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String state = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        Instant now = clock.instant();
        Instant expires = now.plus(SESSION_TTL);
        UUID id = jdbc.queryForObject("INSERT INTO embedded_signup_session (state_hash, created_by, created_at, expires_at, mode) "
                + "VALUES (?, ?, ?, ?, ?) RETURNING id", UUID.class, sha256Hex(state), caller.id(), ts(now), ts(expires), mode);
        return new Session(id, state, platform.appId(), platform.configId(), api.graphVersion(), expires, mode);
    }

    /** Records that the pop-up was cancelled or failed, with the step and Meta's session ID. Diagnostic only: no number changes. */
    public void event(UserRef caller, UUID sessionId, String type, String currentStep, String errorCode,
                      String errorMessage, String metaSessionId) {
        access.requireAdmin(caller);
        String outcome = switch (type == null ? "" : type) {
            case "CANCEL" -> "CANCELLED";
            case "ERROR" -> "ERROR";
            default -> throw ApiException.badRequest("event_type_unknown", "The pop-up sent an event this service does not know.");
        };
        Map<String, String> detail = new java.util.LinkedHashMap<>();
        detail.put("step", clip(currentStep));
        detail.put("code", clip(errorCode));
        detail.put("message", clip(errorMessage));
        int updated = jdbc.update("UPDATE embedded_signup_session SET outcome = ?, last_step = ?, meta_session_id = ?, "
                        + "error = CAST(? AS jsonb) WHERE id = ? AND created_by = ? AND used_at IS NULL",
                outcome, clip(currentStep), clip(metaSessionId), toJson(detail), sessionId, caller.id());
        if (updated == 0) {
            throw ApiException.badRequest("session_not_found", "This sign-up was not started here. Start again.");
        }
    }

    /**
     * Finishes a sign-up (plan 23, §2 steps 5–12). The state is claimed first, so a replay fails. Each check is made with Meta
     * before anything is saved; a failed check saves nothing. A failed subscription or registration still saves the number, and
     * the page shows the failure with Try again.
     */
    public NumberView complete(UserRef caller, String stateIn, String codeIn, String wabaIdIn, String phoneNumberIdIn,
                               String businessIdIn, String pinIn) {
        access.requireAdmin(caller);
        limiter.check(caller.id());
        requireEnabled();
        String state = trimToNull(stateIn);
        String code = trimToNull(codeIn);
        String wabaId = requireDigits(wabaIdIn, "waba_id_not_numeric", "The WhatsApp Business Account ID is digits only.");
        String pnidHint = trimToNull(phoneNumberIdIn);
        if (pnidHint != null) {
            pnidHint = requireDigits(pnidHint, "phone_number_id_not_numeric", "The Phone Number ID is digits only.");
        }
        String businessId = trimToNull(businessIdIn);
        if (businessId != null && !DIGITS.matcher(businessId).matches()) {
            throw ApiException.badRequest("business_id_not_numeric", "The business ID is digits only.");
        }
        String pin = trimToNull(pinIn);
        if (pin != null && !PIN.matcher(pin).matches()) {
            throw ApiException.badRequest("pin_invalid", "The two-step PIN is six digits.");
        }
        if (code == null) {
            throw ApiException.badRequest("code_missing", "The pop-up did not return a code. Start again.");
        }
        if (state == null) {
            throw ApiException.badRequest("session_not_found", "This sign-up was not started here. Start again.");
        }
        String tenant = tenant();

        SessionRow session = sessionByState(state).orElseThrow(() ->
                ApiException.badRequest("session_not_found", "This sign-up was not started here. Start again."));
        if (!caller.id().equals(session.createdBy())) {
            throw ApiException.forbidden("session_not_yours", "Another admin started this sign-up. Start again yourself.");
        }
        Instant now = clock.instant();
        if (session.usedAt() != null) {
            throw ApiException.conflict("session_used", "This sign-up was already used. Start again.");
        }
        if (!session.expiresAt().isAfter(now)) {
            throw new ApiException(HttpStatus.GONE, "session_expired", "This sign-up is more than 10 minutes old. Start again.");
        }
        final boolean coexistence = MODE_COEXISTENCE.equals(session.mode());
        if (!coexistence && pnidHint == null) {
            throw ApiException.badRequest("phone_number_id_missing", "Choose the number to connect.");
        }
        int claimed = jdbc.update("UPDATE embedded_signup_session SET used_at = ?, waba_id = ?, phone_number_id = ? "
                + "WHERE id = ? AND used_at IS NULL AND expires_at > ?", ts(now), wabaId, pnidHint, session.id(), ts(now));
        if (claimed == 0) {
            throw ApiException.conflict("session_used", "This sign-up was already used. Start again.");
        }

        // 6. The business token, from the code. The code is valid for five minutes after the pop-up.
        String token;
        try {
            token = graph.exchangeCode(STEP_EXCHANGE, platform.appId(), platform.appSecret(), code);
        } catch (MetaCallException e) {
            throw refused(session.id(), HttpStatus.UNPROCESSABLE_ENTITY, "code_exchange_failed",
                    "Meta did not accept the sign-up code. Start again.", e.error());
        }

        // 7. debug_token: the token must be ours, valid, with both permissions, and must reach the WABA the browser named.
        JsonNode debug;
        try {
            debug = graph.debugToken(STEP_DEBUG, platform.appId(), platform.appSecret(), token);
        } catch (MetaCallException e) {
            throw refused(session.id(), HttpStatus.UNPROCESSABLE_ENTITY, "token_not_valid",
                    "Meta could not confirm the sign-up. Start again.", e.error());
        }
        if (!debug.path("is_valid").asBoolean(false) || !platform.appId().equals(debug.path("app_id").asText(""))) {
            throw refused(session.id(), HttpStatus.UNPROCESSABLE_ENTITY, "token_not_valid",
                    "Meta did not accept the sign-up for this app. Start again.", null);
        }
        Set<String> scopes = textSet(debug.path("scopes"));
        if (!scopes.containsAll(PERMISSIONS)) {
            throw refused(session.id(), HttpStatus.UNPROCESSABLE_ENTITY, "token_not_valid",
                    "The sign-up did not grant WhatsApp access. Start again and allow it.", null);
        }
        for (String permission : PERMISSIONS) {
            if (!targetsOf(debug.path("granular_scopes"), permission).contains(wabaId)) {
                throw refused(session.id(), HttpStatus.UNPROCESSABLE_ENTITY, "waba_not_granted",
                        "The sign-up does not reach that WhatsApp Business Account. Choose it again.", null);
            }
        }
        Instant tokenExpires = debug.path("expires_at").asLong(0) > 0 ? Instant.ofEpochSecond(debug.path("expires_at").asLong()) : null;

        // 8. The number, and that it belongs to the WABA. Coexistence: the number is the one of the WABA that is on the phone app.
        final String pnid = coexistence ? coexistenceNumber(session.id(), token, wabaId, pnidHint) : pnidHint;
        NumberInfo info;
        try {
            info = graph.number(STEP_NUMBER, token, pnid);
        } catch (MetaCallException e) {
            throw refused(session.id(), HttpStatus.UNPROCESSABLE_ENTITY, "number_check_failed",
                    "Meta could not read that number. Start again.", e.error());
        }
        Set<String> wabaNumbers;
        try {
            wabaNumbers = graph.wabaNumberIds(STEP_WABA, token, wabaId);
        } catch (MetaCallException e) {
            throw refused(session.id(), HttpStatus.UNPROCESSABLE_ENTITY, "waba_not_granted",
                    "The sign-up does not reach that WhatsApp Business Account. Choose it again.", e.error());
        }
        if (!wabaNumbers.contains(pnid)) {
            throw refused(session.id(), HttpStatus.UNPROCESSABLE_ENTITY, "number_not_in_waba",
                    "This number is not in that WhatsApp Business Account. Check both.", null);
        }
        if (coexistence && !info.isOnBizApp()) {
            throw refused(session.id(), HttpStatus.UNPROCESSABLE_ENTITY, "number_not_on_biz_app",
                    "Meta says this number is not on the WhatsApp Business app. Connect it without keeping the app.", null);
        }
        if (!coexistence && info.isOnBizApp()) {
            // Registering a number that is on the phone app takes it off the phone: refuse, and point to coexistence.
            throw refused(session.id(), HttpStatus.UNPROCESSABLE_ENTITY, "number_on_biz_app",
                    "This number is on the WhatsApp Business app. Connect it with keeping the app, so it stays on the phone.", null);
        }

        // 9. Ownership: the number and the WABA must not belong to another tenant.
        String owner = ownerOf(pnid);
        if (owner != null && !owner.equals(tenant)) {
            throw refused(session.id(), HttpStatus.CONFLICT, "number_owned_elsewhere",
                    "This number is already connected to another account.", null);
        }
        Integer wabaElsewhere = jdbc.queryForObject("SELECT count(*) FROM common.channel_number "
                + "WHERE provider = ? AND waba_id = ? AND tenant_id <> ?", Integer.class, PROVIDER, wabaId, tenant);
        if (wabaElsewhere != null && wabaElsewhere > 0) {
            throw refused(session.id(), HttpStatus.CONFLICT, "waba_owned_elsewhere",
                    "This WhatsApp Business Account is already connected to another account.", null);
        }
        Optional<Existing> existing = existing(pnid);
        if (existing.isEmpty() && countNumbers() >= numbers.numberLimit()) {
            throw refused(session.id(), HttpStatus.CONFLICT, "too_many_numbers",
                    "This account already has the most WhatsApp numbers it can have.", null);
        }

        // 10. Subscribe the WABA to our app. A failure is kept on the number, not thrown.
        MetaError failure = null;
        Instant subscribedAt = existing.map(Existing::subscribedAt).orElse(null);
        try {
            graph.subscribe(STEP_SUBSCRIBE, token, wabaId);
            subscribedAt = now;
        } catch (MetaCallException e) {
            failure = e.error();
        }
        // 11. Registration, with the PIN the admin gave. The PIN is used once and never stored.
        Instant registeredAt = existing.map(Existing::registeredAt).orElse(null);
        if (coexistence) {
            // Never registered: the number stays on the phone app. The stamp is the connect time, so it reads as connected.
            registeredAt = now;
        } else if (pin != null) {
            try {
                graph.register(STEP_REGISTER, token, pnid, pin);
                registeredAt = now;
            } catch (MetaCallException e) {
                failure = e.error();
            }
        }

        // 12. Save everything in one transaction, after the Meta calls.
        final MetaError saved = failure;
        final Instant registered = registeredAt;
        final Instant subscribed = subscribedAt;
        final boolean reconnect = existing.isPresent();
        final boolean makeDefault = !reconnect && countDefaults() == 0;
        final String encrypted = cipher.encrypt(token);
        final String verifiedName = info.verifiedName();
        final String displayPhone = info.displayPhone();
        tx.executeWithoutResult(status -> {
            int owned = jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id, label, waba_id, meta_app) "
                            + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (provider, external_id) DO UPDATE SET label = EXCLUDED.label, "
                            + "waba_id = EXCLUDED.waba_id, meta_app = EXCLUDED.meta_app "
                            + "WHERE common.channel_number.tenant_id = EXCLUDED.tenant_id",
                    PROVIDER, pnid, tenant, verifiedName, wabaId, MetaAppKind.PLATFORM);
            if (owned == 0) {
                throw ApiException.conflict("number_owned_elsewhere", "This number is already connected to another account.");
            }
            // The label and the default number are kept on a reconnect (new rows take the Meta name and become the default if first).
            jdbc.update("INSERT INTO whatsapp_config (phone_number_id, label, is_default, waba_id, access_token_enc, display_phone, "
                            + "verified_name, registered_at, subscribed_apps_at, last_check_at, last_check_ok, last_error, updated_by, updated_at, "
                            + "business_id, token_source, token_expires_at, disconnected_at, disconnect_reason, coexistence, onboarded_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, 'EMBEDDED', ?, NULL, NULL, ?, ?) "
                            + "ON CONFLICT (phone_number_id) DO UPDATE SET waba_id = EXCLUDED.waba_id, "
                            + "access_token_enc = EXCLUDED.access_token_enc, display_phone = EXCLUDED.display_phone, "
                            + "verified_name = EXCLUDED.verified_name, registered_at = EXCLUDED.registered_at, "
                            + "subscribed_apps_at = EXCLUDED.subscribed_apps_at, last_check_at = EXCLUDED.last_check_at, "
                            + "last_check_ok = EXCLUDED.last_check_ok, last_error = EXCLUDED.last_error, "
                            + "updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at, business_id = EXCLUDED.business_id, "
                            + "token_source = 'EMBEDDED', token_expires_at = EXCLUDED.token_expires_at, "
                            + "disconnected_at = NULL, disconnect_reason = NULL, coexistence = EXCLUDED.coexistence, "
                            + "onboarded_at = EXCLUDED.onboarded_at",
                    pnid, verifiedName, makeDefault, wabaId, encrypted, displayPhone, verifiedName, ts(registered), ts(subscribed),
                    ts(now), saved == null, toJson(saved), caller.id(), ts(now), businessId, ts(tokenExpires), coexistence,
                    coexistence ? ts(now) : null);
            // The password-recovery draft, kept for a tenant that already has one (ON CONFLICT DO NOTHING)
            PasswordRecoveryTemplate.seedDraft(jdbc, json, tenant, wabaId, caller.id(), now);
            if (coexistence) {
                // A new connection may ask for its one-time syncs again (plan 29, §2): the rows of an earlier connection go
                jdbc.update("DELETE FROM phone_sync WHERE phone_number_id = ?", pnid);
            }
            jdbc.update("UPDATE embedded_signup_session SET outcome = ?, waba_id = ?, phone_number_id = ?, last_step = ?, "
                            + "error = CAST(? AS jsonb) WHERE id = ?",
                    saved == null ? "CONNECTED" : "SAVED_WITH_ERROR", wabaId, pnid, saved == null ? null : saved.step(),
                    toJson(saved), session.id());
            jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, ?, ?::text[], ?, ?)",
                    AREA, reconnect ? "reconnected" : "connected",
                    "{access_token,business_id,coexistence,meta_app,phone_number_id,token_source,waba_id}",
                    saved == null ? "ok" : "saved_with_meta_error", caller.id());
        });
        return numbers.viewOf(pnid);
    }

    /** Retries Meta's registration for a saved Embedded Signup number, with the PIN the admin gives now. */
    public NumberView register(UserRef caller, String phoneNumberId, String pinIn) {
        access.requireAdmin(caller);
        limiter.check(caller.id());
        requireEnabled();
        String pnid = requireDigits(phoneNumberId, "phone_number_id_not_numeric", "The Phone Number ID is digits only.");
        String pin = trimToNull(pinIn);
        if (pin == null || !PIN.matcher(pin).matches()) {
            throw ApiException.badRequest("pin_invalid", "The two-step PIN is six digits.");
        }
        Config config = embeddedConfig(pnid);
        if (config.coexistence()) {
            throw ApiException.conflict("coexistence_no_register", "This number is on the WhatsApp Business app. "
                    + "Registering it would take it off the phone, so it is not done.");
        }
        Instant now = clock.instant();
        try {
            graph.register(STEP_REGISTER, readToken(config), pnid, pin);
            jdbc.update("UPDATE whatsapp_config SET registered_at = ?, updated_by = ?, updated_at = ?, "
                    + "last_error = CASE WHEN last_error->>'step' = ? THEN NULL ELSE last_error END WHERE phone_number_id = ?",
                    ts(now), caller.id(), ts(now), STEP_REGISTER, pnid);
            audit(caller, "registered", "ok");
        } catch (MetaCallException e) {
            jdbc.update("UPDATE whatsapp_config SET last_error = CAST(? AS jsonb), updated_by = ?, updated_at = ? WHERE phone_number_id = ?",
                    toJson(e.error()), caller.id(), ts(now), pnid);
            audit(caller, "registered", "meta_error");
        }
        return numbers.viewOf(pnid);
    }

    /** Retries Meta's subscription of the number's WABA to our app. */
    public NumberView subscribe(UserRef caller, String phoneNumberId) {
        access.requireAdmin(caller);
        limiter.check(caller.id());
        requireEnabled();
        String pnid = requireDigits(phoneNumberId, "phone_number_id_not_numeric", "The Phone Number ID is digits only.");
        Config config = embeddedConfig(pnid);
        Instant now = clock.instant();
        try {
            graph.subscribe(STEP_SUBSCRIBE, readToken(config), config.wabaId());
            jdbc.update("UPDATE whatsapp_config SET subscribed_apps_at = ?, updated_by = ?, updated_at = ?, "
                    + "last_error = CASE WHEN last_error->>'step' = ? THEN NULL ELSE last_error END WHERE phone_number_id = ?",
                    ts(now), caller.id(), ts(now), STEP_SUBSCRIBE, pnid);
            audit(caller, "subscribed", "ok");
        } catch (MetaCallException e) {
            jdbc.update("UPDATE whatsapp_config SET last_error = CAST(? AS jsonb), updated_by = ?, updated_at = ? WHERE phone_number_id = ?",
                    toJson(e.error()), caller.id(), ts(now), pnid);
            audit(caller, "subscribed", "meta_error");
        }
        return numbers.viewOf(pnid);
    }

    // ------------------------------------------------------------------ helpers

    private void requireEnabled() {
        if (!enabled()) {
            throw new ApiException(HttpStatus.CONFLICT, "embedded_signup_off",
                    "Connecting with Meta is not set up on this server. Use the manual entry, or ask whoever runs the service.");
        }
    }

    /** Records the refusal on the session and returns the exception to throw. */
    private EmbeddedSignupRefused refused(UUID sessionId, HttpStatus status, String code, String message, MetaError meta) {
        String step = meta != null ? meta.step() : code;
        jdbc.update("UPDATE embedded_signup_session SET outcome = 'REFUSED', last_step = ?, error = CAST(? AS jsonb) WHERE id = ?",
                clip(step), toJson(meta != null ? meta : new MetaError(step, null, null, null, message)), sessionId);
        return new EmbeddedSignupRefused(status, code, message, meta);
    }

    private Optional<SessionRow> sessionByState(String state) {
        return jdbc.query("SELECT id, created_by, expires_at, used_at, mode FROM embedded_signup_session WHERE state_hash = ?",
                        (rs, i) -> new SessionRow(rs.getObject("id", UUID.class), rs.getObject("created_by", UUID.class),
                                instant(rs.getTimestamp("expires_at")), instant(rs.getTimestamp("used_at")), rs.getString("mode")),
                        sha256Hex(state))
                .stream().findFirst();
    }

    private Optional<Existing> existing(String pnid) {
        return jdbc.query("SELECT registered_at, subscribed_apps_at FROM whatsapp_config WHERE phone_number_id = ?",
                (rs, i) -> new Existing(instant(rs.getTimestamp("registered_at")), instant(rs.getTimestamp("subscribed_apps_at"))),
                pnid).stream().findFirst();
    }

    /** A number saved through Embedded Signup. Anything else is refused: its token is not ours to renew this way. */
    private Config embeddedConfig(String pnid) {
        List<Config> rows = jdbc.query("SELECT waba_id, token_source, access_token_enc, coexistence FROM whatsapp_config "
                        + "WHERE phone_number_id = ?",
                (rs, i) -> new Config(rs.getString("waba_id"), rs.getString("token_source"), rs.getString("access_token_enc"),
                        rs.getBoolean("coexistence")), pnid);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "number_not_found", "No WhatsApp number with that ID is connected.");
        }
        Config config = rows.get(0);
        if (!MetaAppKind.EMBEDDED.equals(config.tokenSource())) {
            throw ApiException.conflict("number_not_embedded", "This number was not connected through Meta's sign-up. Use the manual entry.");
        }
        return config;
    }

    /**
     * Coexistence: the number of the WABA that is on the WhatsApp Business app. The browser's hint, if given, must be one of
     * them. Without a hint there must be exactly one; a choice is then made by the admin, not guessed.
     */
    private String coexistenceNumber(UUID sessionId, String token, String wabaId, String hint) {
        Set<String> onApp;
        try {
            onApp = graph.wabaCoexistenceNumberIds(STEP_WABA, token, wabaId);
        } catch (MetaCallException e) {
            throw refused(sessionId, HttpStatus.UNPROCESSABLE_ENTITY, "waba_not_granted",
                    "The sign-up does not reach that WhatsApp Business Account. Choose it again.", e.error());
        }
        if (hint != null) {
            if (!onApp.contains(hint)) {
                throw refused(sessionId, HttpStatus.UNPROCESSABLE_ENTITY, "number_not_on_biz_app",
                        "That number is not on the WhatsApp Business app of this account. Choose it again.", null);
            }
            return hint;
        }
        if (onApp.size() != 1) {
            throw refused(sessionId, HttpStatus.UNPROCESSABLE_ENTITY, "coexistence_number_unknown", onApp.isEmpty()
                    ? "No number of this account is on the WhatsApp Business app. Check the phone, or connect without keeping the app."
                    : "More than one number of this account is on the WhatsApp Business app. Choose the number.", null);
        }
        return onApp.iterator().next();
    }

    private String readToken(Config config) {
        try {
            return cipher.decrypt(config.accessTokenEnc());
        } catch (RuntimeException e) {
            throw ApiException.badRequest("access_token_unreadable",
                    "The saved access token can't be read. Check CRM_ENCRYPTION_KEY, then connect the number again.");
        }
    }

    private void audit(UserRef caller, String action, String outcome) {
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, ?, ?::text[], ?, ?)",
                AREA, action, "{}", outcome, caller.id());
    }

    private int countNumbers() {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM whatsapp_config", Integer.class);
        return n == null ? 0 : n;
    }

    private int countDefaults() {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM whatsapp_config WHERE is_default", Integer.class);
        return n == null ? 0 : n;
    }

    private String ownerOf(String pnid) {
        List<String> owners = jdbc.queryForList("SELECT tenant_id FROM common.channel_number WHERE provider = ? AND external_id = ?",
                String.class, PROVIDER, pnid);
        return owners.isEmpty() ? null : owners.get(0);
    }

    /** The granted target IDs (WABAs) of one permission, from debug_token's granular_scopes. */
    private static Set<String> targetsOf(JsonNode granular, String permission) {
        Set<String> ids = new HashSet<>();
        for (JsonNode scope : granular) {
            if (permission.equals(scope.path("scope").asText())) {
                scope.path("target_ids").forEach(id -> ids.add(id.asText()));
            }
        }
        return ids;
    }

    private static Set<String> textSet(JsonNode array) {
        Set<String> out = new HashSet<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            return null;
        }
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static String requireDigits(String value, String code, String message) {
        String trimmed = trimToNull(value);
        if (trimmed == null || !DIGITS.matcher(trimmed).matches()) {
            throw ApiException.badRequest(code, message);
        }
        return trimmed;
    }

    private Timestamp ts(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static String clip(String text) {
        if (text == null) {
            return null;
        }
        return text.length() <= TEXT_MAX ? text : text.substring(0, TEXT_MAX);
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
}
