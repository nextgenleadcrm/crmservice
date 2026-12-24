package com.kvs.crm.ai.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.ai.prompt.AgentTexts;
import com.kvs.crm.ai.provider.AiCallException;
import com.kvs.crm.ai.provider.AiConnection;
import com.kvs.crm.ai.provider.AiGateway;
import com.kvs.crm.ai.provider.AiPrompt;
import com.kvs.crm.ai.provider.AiPrompt.Role;
import com.kvs.crm.ai.provider.AiPrompt.Turn;
import com.kvs.crm.ai.provider.AiProviderKind;
import com.kvs.crm.ai.provider.AiProviderKind.IndiaRoute;
import com.kvs.crm.ai.provider.BaseUrlGuard;
import com.kvs.crm.ai.provider.AiRawAnswer;
import com.kvs.crm.ai.usage.AiUsageLog;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.booking.service.WindowMessages;
import com.kvs.crm.channel.service.SecretCipher;
import com.kvs.crm.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * The tenant's AI setup (plan 21): one row in its own ai_config. Admins change it; managers read it. The key is
 * encrypted and never returned. It goes only to the route it was saved for: a new provider or base URL needs its key typed
 * again, so nobody can send a saved key to an address of their own.
 */
@Service
public class AiConfigService {

    static final String AREA = "ai";
    private static final int CONTEXT_MAX = 8000;
    private static final int TEXT_MAX = 500;
    private static final int DEFAULT_MAX_REPLIES = 3;
    private static final List<String> EFFORTS = List.of("low", "medium", "high");

    /**
     * What an admin sends. A blank key keeps the saved one; null for the confirmation, a switch or a limit keeps what is saved.
     * dailyTokenCap 0 is no limit. moreTexts: the fixed texts of the other languages by code; a language left out keeps what is
     * saved, and a blank text goes back to the built-in one. English and Hindi have only their handover text there. toString shows no key.
     */
    public record SaveRequest(String provider, String baseUrl, String model, String effort, String apiKey, Boolean indiaConfirmed, Boolean enabled,
                              Boolean autoReply, Integer maxRepliesPerLead, Integer dailyTokenCap, String businessContext, String disclosureEn, String disclosureHi, String emergencyEn, String emergencyHi,
                              Map<String, AgentTexts.Text> moreTexts) {
        @Override
        public String toString() {
            return "SaveRequest[provider=" + provider + ", baseUrl=" + baseUrl + ", model=" + model + ", effort=" + effort
                    + ", apiKey=***, indiaConfirmed=" + indiaConfirmed + ", enabled=" + enabled
                    + ", autoReply=" + autoReply + "]";
        }
    }

    /** A route to try. A blank key uses the saved one, for the saved provider and base URL only. */
    public record TestRequest(String provider, String baseUrl, String model, String apiKey) {
        @Override
        public String toString() {
            return "TestRequest[provider=" + provider + ", baseUrl=" + baseUrl + ", model=" + model + ", apiKey=***]";
        }
    }

    public record TestResult(boolean ok, String error, String message) {
    }

    public record ProviderView(String id, String defaultModel) {
    }

    /**
     * The setup without the key. The four texts, and those in moreTexts, are null where the built-in one is used. textLanguages: the
     * languages to write them in, which are the built-in ones, the ones of the booking messages and any that has a text already.
     */
    public record ConfigView(boolean configured, boolean encryptionReady, String provider, String baseUrl, String model, String effort,
                             boolean hasKey, boolean keyUsable, String indiaRoute, Instant indiaConfirmedAt, String indiaConfirmedBy, boolean enabled,
                             boolean autoReply, int maxRepliesPerLead, Integer dailyTokenCap,
                             String businessContext, String disclosureEn, String disclosureHi, String emergencyEn, String emergencyHi,
                             Map<String, AgentTexts.Text> moreTexts, List<String> textLanguages, AgentTexts defaultTexts, List<ProviderView> providers, Instant updatedAt, String updatedBy) {
    }

    /** What a model call needs */
    public record Ready(AiConnection connection, String businessContext, AgentTexts texts, boolean indiaConfirmed, boolean enabled,
                        int maxReplies, Integer dailyTokenCap) {
    }

    private record Row(AiProviderKind provider, String baseUrl, String model, String effort, String keyEnc, UUID indiaBy, Instant indiaAt,
                       String indiaByName, boolean enabled, boolean autoReply, int maxReplies, Integer dailyCap, String context, String disclosureEn, String disclosureHi, String emergencyEn, String emergencyHi,
                       Map<String, AgentTexts.Text> moreTexts, Instant updatedAt, String updatedByName) {
    }

    private record Route(AiProviderKind provider, String baseUrl, String model) {
    }

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final LeadAccess access;
    private final AiGateway gateway;
    private final BaseUrlGuard urls;
    private final AiUsageLog usage;
    private final WindowMessages messages;
    private final ObjectMapper json;
    private final Clock clock;

    public AiConfigService(JdbcTemplate jdbc, SecretCipher cipher, LeadAccess access, AiGateway gateway, BaseUrlGuard urls, AiUsageLog usage,
                           WindowMessages messages, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.access = access;
        this.gateway = gateway;
        this.urls = urls;
        this.usage = usage;
        this.messages = messages;
        this.json = json;
        this.clock = clock;
    }

    public ConfigView view(UserRef caller) {
        access.requireManager(caller);
        return toView(row().orElse(null));
    }

    @Transactional
    public ConfigView save(UserRef caller, SaveRequest request) {
        access.requireAdmin(caller);
        Route route = route(request.provider(), request.baseUrl(), request.model());
        String effort = trimToNull(request.effort()) == null ? "low" : request.effort().trim();
        if (!EFFORTS.contains(effort)) {
            throw ApiException.badRequest("bad_effort", "The effort must be low, medium or high.");
        }
        String context = text("businessContext", request.businessContext(), CONTEXT_MAX);
        String disclosureEn = text("disclosureEn", request.disclosureEn(), TEXT_MAX);
        String disclosureHi = text("disclosureHi", request.disclosureHi(), TEXT_MAX);
        String emergencyEn = text("emergencyEn", request.emergencyEn(), TEXT_MAX);
        String emergencyHi = text("emergencyHi", request.emergencyHi(), TEXT_MAX);
        requireEncryption();

        Row old = row().orElse(null);
        Map<String, AgentTexts.Text> oldTexts = old == null ? Map.of() : old.moreTexts();
        Map<String, AgentTexts.Text> moreTexts = moreTexts(oldTexts, request.moreTexts());
        String key = trimToNull(request.apiKey());
        if (key == null && (old == null || !sameAddress(old, route))) {
            throw ApiException.badRequest("key_required", "Enter the API key for this provider.");
        }
        String keyEnc = key == null ? old.keyEnc() : cipher.encrypt(key);

        // The confirmation belongs to one route. Another provider, address or model has to be confirmed again.
        boolean sameRoute = old != null && sameAddress(old, route) && old.model().equals(route.model());
        UUID indiaBy = sameRoute ? old.indiaBy() : null;
        Instant indiaAt = sameRoute ? old.indiaAt() : null;
        if (Boolean.FALSE.equals(request.indiaConfirmed())) {
            indiaBy = null;
            indiaAt = null;
        } else if (Boolean.TRUE.equals(request.indiaConfirmed()) && indiaAt == null) {
            if (route.provider().indiaRoute(route.baseUrl(), route.model()) == IndiaRoute.NOT_AVAILABLE) {
                throw ApiException.badRequest("india_not_available", "This provider and model process data outside India, so this can't be confirmed.");
            }
            indiaBy = caller.id();
            indiaAt = clock.instant();
        }
        // On means that patients' messages go to the provider. The India confirmation is a record and doesn't decide it, but
        // another route is off until an admin switches it on.
        boolean enabled = request.enabled() == null ? sameRoute && old.enabled() : request.enabled();

        // Another step on top: the agent writes to patients by itself. It goes off with the first switch.
        if (Boolean.TRUE.equals(request.autoReply()) && !enabled) {
            throw ApiException.badRequest("ai_off", "Switch the AI agent on first.");
        }
        boolean autoReply = enabled && (request.autoReply() == null ? old != null && old.autoReply() : request.autoReply());
        int maxReplies = request.maxRepliesPerLead() != null ? request.maxRepliesPerLead() : old == null ? DEFAULT_MAX_REPLIES : old.maxReplies();
        Integer dailyCap = request.dailyTokenCap() == null ? (old == null ? null : old.dailyCap())
                : request.dailyTokenCap() == 0 ? null : request.dailyTokenCap();
        if (maxReplies < 1 || maxReplies > 10 || (dailyCap != null && dailyCap < 0)) {
            throw ApiException.badRequest("bad_cap", "The agent can send 1 to 10 replies per lead, and the daily limit can't be below 0.");
        }

        jdbc.update("INSERT INTO ai_config (tenant_id, provider, base_url, model, effort, api_key_enc, india_confirmed_by, india_confirmed_at, enabled, auto_reply, max_replies_per_lead, daily_token_cap, "
                        + "business_context, disclosure_text_en, disclosure_text_hi, emergency_text_en, emergency_text_hi, more_texts, updated_by, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?) "
                        + "ON CONFLICT (tenant_id) DO UPDATE SET provider = EXCLUDED.provider, base_url = EXCLUDED.base_url, model = EXCLUDED.model, "
                        + "effort = EXCLUDED.effort, api_key_enc = EXCLUDED.api_key_enc, india_confirmed_by = EXCLUDED.india_confirmed_by, "
                        + "india_confirmed_at = EXCLUDED.india_confirmed_at, enabled = EXCLUDED.enabled, auto_reply = EXCLUDED.auto_reply, "
                        + "max_replies_per_lead = EXCLUDED.max_replies_per_lead, daily_token_cap = EXCLUDED.daily_token_cap, business_context = EXCLUDED.business_context, "
                        + "disclosure_text_en = EXCLUDED.disclosure_text_en, disclosure_text_hi = EXCLUDED.disclosure_text_hi, "
                        + "emergency_text_en = EXCLUDED.emergency_text_en, emergency_text_hi = EXCLUDED.emergency_text_hi, more_texts = EXCLUDED.more_texts, "
                        + "updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
                tenant(), route.provider().name(), route.baseUrl(), route.model(), effort, keyEnc, indiaBy,
                indiaAt == null ? null : Timestamp.from(indiaAt), enabled, autoReply, maxReplies, dailyCap, context, disclosureEn, disclosureHi, emergencyEn, emergencyHi,
                write(moreTexts), caller.id(), Timestamp.from(clock.instant()));

        List<String> changed = new ArrayList<>();
        note(changed, "provider", old == null ? null : old.provider(), route.provider());
        note(changed, "base_url", old == null ? null : old.baseUrl(), route.baseUrl());
        note(changed, "model", old == null ? null : old.model(), route.model());
        note(changed, "effort", old == null ? null : old.effort(), effort);
        note(changed, "business_context", old == null ? null : old.context(), context);
        note(changed, "disclosure_en", old == null ? null : old.disclosureEn(), disclosureEn);
        note(changed, "disclosure_hi", old == null ? null : old.disclosureHi(), disclosureHi);
        note(changed, "emergency_en", old == null ? null : old.emergencyEn(), emergencyEn);
        note(changed, "emergency_hi", old == null ? null : old.emergencyHi(), emergencyHi);
        for (String language : WindowMessages.LANGUAGES) {
            note(changed, "texts_" + language, oldTexts.get(language), moreTexts.get(language));
        }
        note(changed, "max_replies", old == null ? DEFAULT_MAX_REPLIES : old.maxReplies(), maxReplies);
        note(changed, "daily_token_cap", old == null ? null : old.dailyCap(), dailyCap);
        if ((old != null && old.autoReply()) != autoReply) {
            changed.add(autoReply ? "auto_reply_on" : "auto_reply_off");
        }
        if (key != null) {
            changed.add("api_key");
        }
        if ((old == null || old.indiaAt() == null) != (indiaAt == null)) {
            changed.add(indiaAt == null ? "india_cleared" : "india_confirmed");
        }
        if ((old != null && old.enabled()) != enabled) {
            changed.add(enabled ? "switched_on" : "switched_off");
        }
        audit(caller, "saved", changed);
        return toView(row().orElseThrow());
    }

    @Transactional
    public void delete(UserRef caller) {
        access.requireAdmin(caller);
        if (jdbc.update("DELETE FROM ai_config WHERE tenant_id = ?", tenant()) > 0) {
            audit(caller, "removed", List.of());
        }
    }

    /** One small call with the typed route. Not in a transaction: the call can take 30 seconds. */
    public TestResult test(UserRef caller, TestRequest request) {
        access.requireAdmin(caller);
        Route route = route(request.provider(), request.baseUrl(), request.model());
        String key = trimToNull(request.apiKey());
        if (key == null) {
            Row saved = row().filter(r -> sameAddress(r, route))
                    .orElseThrow(() -> ApiException.badRequest("key_required", "Enter the API key for this provider."));
            key = decrypt(saved);
        }
        AiConnection connection = new AiConnection(route.provider(), route.baseUrl(), route.model(), "low", key);
        AiUsageLog.Call call = new AiUsageLog.Call(AiUsageLog.Mode.TEST_KEY, caller.id(), null);
        long start = System.nanoTime();
        try {
            AiRawAnswer answer = gateway.generate(connection, new AiPrompt("You test a connection. Answer with JSON only.",
                            "Answer with action \"reply\", reply \"ok\", reason \"none\" and language \"en\".",
                            List.of(new Turn(Role.CUSTOMER, "Test"))));
            usage.write(call, connection, "REPLIED", answer.usage(), (System.nanoTime() - start) / 1_000_000);
            return new TestResult(true, null, null);
        } catch (AiCallException e) {
            usage.write(call, connection, AiUsageLog.ERROR, AiRawAnswer.Usage.NONE, (System.nanoTime() - start) / 1_000_000);
            return new TestResult(false, e.code().id(), e.code().text());
        }
    }

    /** The saved setup with its key, or 409 ai_not_configured. For our own services: the caller checks who may use it. */
    public Ready requireReady() {
        Row row = row().orElseThrow(() -> ApiException.conflict("ai_not_configured", "An admin has to set up the AI agent first."));
        return new Ready(new AiConnection(row.provider(), row.baseUrl(), row.model(), row.effort(), decrypt(row)), row.context(),
                AgentTexts.orDefaults(row.disclosureEn(), row.disclosureHi(), row.emergencyEn(), row.emergencyHi(), row.moreTexts()), row.indiaAt() != null, row.enabled(),
                row.maxReplies(), row.dailyCap());
    }

    /** As requireReady, for a call that shows the provider a patient's words: it must be switched on */
    public Ready requireLive() {
        Ready ready = requireReady();
        if (!ready.enabled()) {
            throw ApiException.conflict("ai_off", "The AI agent is switched off.");
        }
        return ready;
    }

    /** Whether requireLive would let a call through */
    public boolean isLive() {
        return row().filter(r -> r.enabled() && usable(r)).isPresent();
    }

    /** The setup for the agent's own replies, or empty while they are off or the key can't be read */
    public Optional<Ready> readyToAutoReply() {
        return isAutoReplyOn(row().orElse(null)) ? Optional.of(requireReady()) : Optional.empty();
    }

    /** Whether the agent answers waiting leads by itself */
    public boolean autoReplyOn() {
        return isAutoReplyOn(row().orElse(null));
    }

    private boolean isAutoReplyOn(Row row) {
        return row != null && row.enabled() && row.autoReply() && usable(row);
    }

    private Route route(String providerId, String baseUrl, String modelId) {
        AiProviderKind provider;
        try {
            provider = AiProviderKind.valueOf(String.valueOf(providerId).trim());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("bad_provider", "Choose a provider.");
        }
        String model = trimToNull(modelId) == null ? provider.defaultModel() : modelId.trim();
        if (model == null || model.length() > 200) {
            throw ApiException.badRequest("model_required", "Enter the model id.");
        }
        return new Route(provider, baseUrl(provider, trimToNull(baseUrl)), model);
    }

    private String baseUrl(AiProviderKind provider, String typed) {
        if (provider == AiProviderKind.BEDROCK || provider == AiProviderKind.ANTHROPIC || provider == AiProviderKind.GEMINI) {
            return null; // their addresses are ours to choose
        }
        if (typed == null) {
            if (provider == AiProviderKind.OPENAI) {
                return null;
            }
            throw ApiException.badRequest("base_url_required", "Enter the API's base URL.");
        }
        String url = typed.replaceAll("/+$", "");
        if (url.length() > 300 || !urls.allowed(url)) {
            throw ApiException.badRequest("bad_base_url", "The base URL must be a public https address.");
        }
        String host = URI.create(url).getHost();
        if (provider == AiProviderKind.OPENAI && !host.equals("api.openai.com") && !host.endsWith(".api.openai.com")) {
            throw ApiException.badRequest("bad_base_url", "For OpenAI the base URL must be an api.openai.com address. Choose OpenAI-compatible for another one.");
        }
        return url;
    }

    private Optional<Row> row() {
        return jdbc.query("SELECT c.*, i.name AS india_by_name, u.name AS updated_by_name FROM ai_config c "
                        + "LEFT JOIN common.users i ON i.id = c.india_confirmed_by AND i.tenant_id = c.tenant_id "
                        + "LEFT JOIN common.users u ON u.id = c.updated_by AND u.tenant_id = c.tenant_id WHERE c.tenant_id = ?",
                (rs, n) -> new Row(AiProviderKind.valueOf(rs.getString("provider")), rs.getString("base_url"), rs.getString("model"),
                        rs.getString("effort"), rs.getString("api_key_enc"), rs.getObject("india_confirmed_by", UUID.class),
                        instant(rs.getTimestamp("india_confirmed_at")), rs.getString("india_by_name"), rs.getBoolean("enabled"),
                        rs.getBoolean("auto_reply"), rs.getInt("max_replies_per_lead"), rs.getObject("daily_token_cap", Integer.class), rs.getString("business_context"),
                        rs.getString("disclosure_text_en"), rs.getString("disclosure_text_hi"), rs.getString("emergency_text_en"),
                        rs.getString("emergency_text_hi"), read(rs.getString("more_texts")), instant(rs.getTimestamp("updated_at")), rs.getString("updated_by_name")),
                tenant()).stream().findFirst();
    }

    private ConfigView toView(Row row) {
        List<ProviderView> providers = java.util.Arrays.stream(AiProviderKind.values())
                .map(p -> new ProviderView(p.name(), p.defaultModel())).toList();
        if (row == null) {
            return new ConfigView(false, cipher.ready(), null, null, null, null, false, false, null, null, null, false,
                    false, DEFAULT_MAX_REPLIES, null, null, null, null, null, null, Map.of(), textLanguages(Map.of()), AgentTexts.DEFAULTS, providers, null, null);
        }
        return new ConfigView(true, cipher.ready(), row.provider().name(), row.baseUrl(), row.model(), row.effort(), true, usable(row),
                row.provider().indiaRoute(row.baseUrl(), row.model()).name(), row.indiaAt(), row.indiaByName(), row.enabled(),
                row.autoReply(), row.maxReplies(), row.dailyCap(), row.context(),
                row.disclosureEn(), row.disclosureHi(), row.emergencyEn(), row.emergencyHi(),
                row.moreTexts(), textLanguages(row.moreTexts()), AgentTexts.DEFAULTS, providers,
                row.updatedAt(), row.updatedByName());
    }

    /** What is saved, with the languages of the request on top. A language with no text left goes out of the map. */
    private static Map<String, AgentTexts.Text> moreTexts(Map<String, AgentTexts.Text> saved, Map<String, AgentTexts.Text> typed) {
        Map<String, AgentTexts.Text> all = new TreeMap<>(saved);
        if (typed != null) {
            typed.forEach((language, text) -> {
                if (!WindowMessages.LANGUAGES.contains(language)) {
                    throw ApiException.badRequest("unknown_language", "Choose one of the languages.");
                }
                String disclosure = text == null ? null : text("disclosure", text.disclosure(), TEXT_MAX);
                String emergency = text == null ? null : text("emergency", text.emergency(), TEXT_MAX);
                String handover = text == null ? null : text("handover", text.handover(), TEXT_MAX);
                if ((language.equals("en") || language.equals("hi")) && (disclosure != null || emergency != null)) {
                    throw ApiException.badRequest("bad_texts", "English and Hindi have their own fields for these texts.");
                }
                if (disclosure == null && emergency == null && handover == null) {
                    all.remove(language);
                } else {
                    all.put(language, new AgentTexts.Text(disclosure, emergency, handover));
                }
            });
        }
        return all;
    }

    private List<String> textLanguages(Map<String, AgentTexts.Text> written) {
        List<String> chosen = messages.chosen();
        return WindowMessages.LANGUAGES.stream().filter(l -> l.equals("en") || l.equals("hi") || AgentTexts.DEFAULTS.more().containsKey(l)
                || chosen.contains(l) || written.containsKey(l)).toList();
    }

    private Map<String, AgentTexts.Text> read(String texts) {
        try {
            return json.readValue(texts, new TypeReference<TreeMap<String, AgentTexts.Text>>() {
            });
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("ai_config.more_texts can't be read", e);
        }
    }

    private String write(Map<String, AgentTexts.Text> texts) {
        try {
            return json.writeValueAsString(texts);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean usable(Row row) {
        try {
            decrypt(row);
            return true;
        } catch (ApiException e) {
            return false;
        }
    }

    private String decrypt(Row row) {
        requireEncryption();
        try {
            return cipher.decrypt(row.keyEnc());
        } catch (RuntimeException e) {
            throw ApiException.conflict("key_unreadable", "The saved key can't be read any more. Enter it again.");
        }
    }

    private void requireEncryption() {
        if (!cipher.ready()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "encryption_not_configured",
                    "The server has no encryption key (CRM_ENCRYPTION_KEY), so settings can't be saved.");
        }
    }

    private void audit(UserRef caller, String action, List<String> fields) {
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, ?, ?::text[], 'ok', ?)",
                AREA, action, "{" + String.join(",", fields) + "}", caller.id());
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant"));
    }

    private static boolean sameAddress(Row row, Route route) {
        return row.provider() == route.provider() && Objects.equals(row.baseUrl(), route.baseUrl());
    }

    private static void note(List<String> changed, String field, Object before, Object after) {
        if (!Objects.equals(before, after)) {
            changed.add(field);
        }
    }

    private static String text(String field, String value, int max) {
        String trimmed = trimToNull(value);
        if (trimmed != null && trimmed.length() > max) {
            throw ApiException.badRequest("text_too_long", field + " can have at most " + max + " characters.");
        }
        return trimmed;
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
