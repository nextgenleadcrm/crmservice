package com.kvs.crm.ai;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.ai.config.AiConfigService;
import com.kvs.crm.ai.config.AiRateLimiter;
import com.kvs.crm.ai.provider.AiCallException;
import com.kvs.crm.ai.provider.AiConnection;
import com.kvs.crm.ai.provider.AiGateway;
import com.kvs.crm.ai.provider.AiPrompt;
import com.kvs.crm.ai.provider.AiRawAnswer;
import com.kvs.crm.ai.provider.AiRawAnswer.Stop;
import com.kvs.crm.ai.provider.AiRawAnswer.Usage;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.channel.service.SettingsRateLimiter;
import com.kvs.crm.routing.RoutingFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The AI Agents API over HTTP, with a stub model: roles, the saved key, the India confirmation and the Playground */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AiAgentsIT {

    static final String KEY = "sk-ai-agents-it-0123456789";
    static final String INDIA_MODEL = "in.anthropic.claude-haiku-5-5";

    @Autowired TestRestTemplate rest;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired SettingsRateLimiter limiter;
    @Autowired AiRateLimiter aiLimiter;
    @Autowired AiConfigService config;
    @MockBean AiGateway gateway;

    @BeforeEach
    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM acmedata.ai_config");
        jdbc.update("DELETE FROM acmedata.ai_usage_log");
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'ai'");
        limiter.reset();
        aiLimiter.reset();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ResponseEntity<Map<String, Object>> call(String who, HttpMethod method, String path, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(auth.login(who, "Password@123").accessToken());
        headers.setContentType(MediaType.APPLICATION_JSON);
        return (ResponseEntity) rest.exchange("/api/v1/ai" + path, method, new HttpEntity<>(body, headers), Map.class);
    }

    private static Map<String, Object> setup(Object... overrides) {
        Map<String, Object> body = new HashMap<>(Map.of("provider", "BEDROCK", "model", INDIA_MODEL, "effort", "low", "apiKey", KEY));
        for (int i = 0; i < overrides.length; i += 2) {
            body.put((String) overrides[i], overrides[i + 1]);
        }
        return body;
    }

    private static Map<String, Object> chat(String... texts) {
        List<Map<String, String>> messages = new java.util.ArrayList<>();
        for (int i = 0; i < texts.length; i++) {
            messages.add(Map.of("role", i % 2 == 0 ? "user" : "assistant", "content", texts[i]));
        }
        return new HashMap<>(Map.of("messages", messages));
    }

    private void modelSays(String action, String reply, String reason) {
        when(gateway.generate(any(), any())).thenReturn(new AiRawAnswer(Stop.DONE,
                "{\"action\":\"%s\",\"reply\":\"%s\",\"reason\":\"%s\",\"language\":\"en\"}".formatted(action, reply, reason), Usage.NONE));
    }

    private void assertError(ResponseEntity<Map<String, Object>> response, int status, String code) {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(response.getBody()).containsEntry("error", code);
    }

    @Test
    void adminsSetItUpManagersReadItAndRepsSeeNothing() {
        assertThat(call("manager@test", HttpMethod.GET, "/config", null).getBody()).containsEntry("configured", false);
        assertError(call("manager@test", HttpMethod.PUT, "/config", setup()), 403, "admins_only");
        assertError(call("manager@test", HttpMethod.POST, "/config/test", setup()), 403, "admins_only");
        assertError(call("manager@test", HttpMethod.DELETE, "/config", null), 403, "admins_only");
        assertError(call("rep1@test", HttpMethod.GET, "/config", null), 403, "managers_only");
        assertError(call("rep1@test", HttpMethod.POST, "/playground", chat("Hi")), 403, "managers_only");
        verify(gateway, never()).generate(any(), any());
    }

    @Test
    void theKeyIsStoredEncryptedNeverReturnedAndNeverLogged() {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        root.addAppender(logged);
        ResponseEntity<Map<String, Object>> saved;
        try {
            modelSays("reply", "ok", "none");
            saved = call("admin@test", HttpMethod.PUT, "/config", setup());
            call("admin@test", HttpMethod.POST, "/config/test", setup());
            call("admin@test", HttpMethod.POST, "/playground", chat("private words"));
        } finally {
            root.detachAppender(logged);
        }
        assertThat(saved.getStatusCode().value()).isEqualTo(200);
        assertThat(saved.getBody()).containsEntry("hasKey", true).containsEntry("keyUsable", true);
        assertThat(saved.getBody().toString()).doesNotContain(KEY);
        assertThat(jdbc.queryForObject("SELECT api_key_enc FROM acmedata.ai_config", String.class)).startsWith("v1:").doesNotContain(KEY);
        assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(m -> m.contains(KEY) || m.contains("private words"));
        assertThat(jdbc.queryForObject("SELECT array_to_string(fields, ',') FROM acmedata.settings_audit WHERE area = 'ai'", String.class))
                .contains("api_key").doesNotContain(KEY);
    }

    @Test
    void aSavedKeyStaysWithItsAddress() {
        assertError(call("admin@test", HttpMethod.PUT, "/config", setup("apiKey", "")), 400, "key_required");
        call("admin@test", HttpMethod.PUT, "/config", setup());
        assertThat(call("admin@test", HttpMethod.PUT, "/config", setup("apiKey", "", "effort", "high")).getBody()).containsEntry("effort", "high");

        Map<String, Object> elsewhere = setup("apiKey", "", "provider", "OPENAI_COMPATIBLE", "baseUrl", "https://8.8.8.8/v1", "model", "m");
        assertError(call("admin@test", HttpMethod.PUT, "/config", elsewhere), 400, "key_required");
        assertError(call("admin@test", HttpMethod.POST, "/config/test", elsewhere), 400, "key_required");
        verify(gateway, never()).generate(any(), any());
    }

    @Test
    void indiaCanBeConfirmedOnlyForARouteInIndiaAndAnotherRouteClearsIt() {
        assertError(call("admin@test", HttpMethod.PUT, "/config",
                setup("model", "global.anthropic.claude-haiku-5-5", "indiaConfirmed", true)), 400, "india_not_available");
        assertError(call("admin@test", HttpMethod.PUT, "/config",
                setup("provider", "ANTHROPIC", "model", "claude-haiku-5-5", "indiaConfirmed", true)), 400, "india_not_available");
        assertError(call("admin@test", HttpMethod.PUT, "/config",
                setup("provider", "GEMINI", "model", "", "indiaConfirmed", true)), 400, "india_not_available");
        // It can be saved for the Playground, with its own model and address
        assertThat(call("admin@test", HttpMethod.PUT, "/config", setup("provider", "GEMINI", "model", "", "baseUrl", "https://8.8.8.8/v1")).getBody())
                .containsEntry("model", "gemini-3.5-flash-lite").containsEntry("baseUrl", null).containsEntry("indiaRoute", "NOT_AVAILABLE");

        Map<String, Object> confirmed = call("admin@test", HttpMethod.PUT, "/config", setup("indiaConfirmed", true)).getBody();
        assertThat(confirmed).containsEntry("indiaRoute", "SUPPORTED");
        assertThat(confirmed.get("indiaConfirmedAt")).isNotNull();
        assertThat(confirmed.get("indiaConfirmedBy")).isNotNull();
        // Saving another field keeps it
        assertThat(call("admin@test", HttpMethod.PUT, "/config", setup("businessContext", "Open daily")).getBody().get("indiaConfirmedAt")).isNotNull();
        assertThat(TenantContext.callAs(RoutingFixtures.TENANT, () -> config.requireReady()).indiaConfirmed()).isTrue();

        Map<String, Object> moved = call("admin@test", HttpMethod.PUT, "/config", setup("model", "global.anthropic.claude-haiku-5-5")).getBody();
        assertThat(moved.get("indiaConfirmedAt")).isNull();
        assertThat(TenantContext.callAs(RoutingFixtures.TENANT, () -> config.requireReady()).indiaConfirmed()).isFalse();
    }

    @Test
    void badSettingsAreRefused() {
        assertError(call("admin@test", HttpMethod.PUT, "/config", setup("provider", "NOPE")), 400, "bad_provider");
        assertError(call("admin@test", HttpMethod.PUT, "/config", setup("effort", "max")), 400, "bad_effort");
        assertError(call("admin@test", HttpMethod.PUT, "/config", setup("provider", "OPENAI_COMPATIBLE", "model", "m")), 400, "base_url_required");
        assertError(call("admin@test", HttpMethod.PUT, "/config",
                setup("provider", "OPENAI_COMPATIBLE", "model", "", "baseUrl", "https://8.8.8.8")), 400, "model_required");
        assertError(call("admin@test", HttpMethod.PUT, "/config",
                setup("provider", "OPENAI_COMPATIBLE", "model", "m", "baseUrl", "https://169.254.169.254")), 400, "bad_base_url");
        assertError(call("admin@test", HttpMethod.PUT, "/config", setup("provider", "OPENAI", "baseUrl", "https://8.8.8.8/v1")), 400, "bad_base_url");
        assertError(call("admin@test", HttpMethod.PUT, "/config", setup("businessContext", "x".repeat(8001))), 400, "text_too_long");
    }

    @Test
    void aFailedTestSaysWhyAndSavesNothing() {
        when(gateway.generate(any(), any())).thenThrow(new AiCallException(AiCallException.Code.INVALID_KEY, "HTTP 401"));
        ResponseEntity<Map<String, Object>> result = call("admin@test", HttpMethod.POST, "/config/test", setup());
        assertThat(result.getStatusCode().value()).isEqualTo(200);
        assertThat(result.getBody()).containsEntry("ok", false).containsEntry("error", "invalid_key");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.ai_config", Integer.class)).isZero();
    }

    @Test
    void thePlaygroundUsesTheSetupAndTheSameChecksAsTheAgent() {
        assertError(call("manager@test", HttpMethod.POST, "/playground", chat("Hi")), 409, "ai_not_configured");
        call("admin@test", HttpMethod.PUT, "/config", setup("businessContext", "Parking is free.", "disclosureEn", "I am a bot."));

        modelSays("reply", "Parking is free.", "none");
        assertThat(call("manager@test", HttpMethod.POST, "/playground", chat("Is parking free?")).getBody())
                .containsEntry("action", "REPLY").containsEntry("reply", "I am a bot.\n\nParking is free.");
        assertThat(call("manager@test", HttpMethod.POST, "/playground", chat("Hi", "Hello", "Is parking free?")).getBody())
                .containsEntry("reply", "Parking is free.");
        ArgumentCaptor<AiConnection> connection = ArgumentCaptor.forClass(AiConnection.class);
        ArgumentCaptor<AiPrompt> prompt = ArgumentCaptor.forClass(AiPrompt.class);
        verify(gateway, org.mockito.Mockito.times(2)).generate(connection.capture(), prompt.capture());
        assertThat(connection.getValue().apiKey()).isEqualTo(KEY);
        assertThat(connection.getValue().model()).isEqualTo(INDIA_MODEL);
        assertThat(prompt.getValue().stableSystem()).contains("No medical advice", "Parking is free.");

        Map<String, Object> hindi = chat("Is parking free?");
        hindi.put("language", "hi");
        assertThat(call("manager@test", HttpMethod.POST, "/playground", hindi).getBody().get("reply").toString())
                .startsWith("आप हमारे ऑटोमेटेड असिस्टेंट").endsWith("Parking is free.");

        modelSays("handoff", "Take two tablets", "medical");
        Map<String, Object> handoff = call("manager@test", HttpMethod.POST, "/playground", chat("Which medicine?")).getBody();
        assertThat(handoff).containsEntry("action", "HANDOFF").containsEntry("reason", "medical")
                .containsEntry("reply", "Thank you for your message. Our team will reply to you here as soon as possible."); // never the model's own words
    }

    @Test
    @SuppressWarnings("unchecked")
    void theFixedTextsAreWrittenPerLanguageAndALanguageLeftOutIsKept() {
        assertThat((List<String>) call("manager@test", HttpMethod.GET, "/config", null).getBody().get("textLanguages")).containsExactly("en", "hi", "ne");
        Map<String, Object> saved = call("admin@test", HttpMethod.PUT, "/config",
                setup("moreTexts", Map.of("ne", Map.of("disclosure", " नमस्ते, म बोट हुँ। "), "bn", Map.of("emergency", "112")))).getBody();
        assertThat((List<String>) saved.get("textLanguages")).containsExactly("en", "hi", "ne", "bn"); // Bengali has a text, so it is shown
        assertThat(((Map<String, Map<String, Object>>) saved.get("moreTexts")).get("ne")).containsEntry("disclosure", "नमस्ते, म बोट हुँ।").containsEntry("emergency", null);

        modelSays("reply", "Yes.", "none");
        Map<String, Object> nepali = chat("Is parking free?");
        nepali.put("language", "ne");
        assertThat(call("manager@test", HttpMethod.POST, "/playground", nepali).getBody()).containsEntry("reply", "नमस्ते, म बोट हुँ।\n\nYes.");

        // English and Hindi have only the handover text here
        assertThat(((Map<String, Map<String, Object>>) call("admin@test", HttpMethod.PUT, "/config", setup("moreTexts", Map.of("hi", Map.of("handover", "हम जवाब देंगे।"))))
                .getBody().get("moreTexts")).get("hi")).containsEntry("handover", "हम जवाब देंगे।");
        modelSays("handoff", "", "medical");
        Map<String, Object> hindi = chat("Which medicine?");
        hindi.put("language", "hi");
        assertThat(call("manager@test", HttpMethod.POST, "/playground", hindi).getBody()).containsEntry("reply", "हम जवाब देंगे।");
        assertError(call("admin@test", HttpMethod.PUT, "/config", setup("moreTexts", Map.of("hi", Map.of("emergency", "112")))), 400, "bad_texts");
        call("admin@test", HttpMethod.PUT, "/config", setup("moreTexts", Map.of("hi", Map.of("handover", ""))));

        // A page from before this field sends none: nothing is lost. A blank one goes back to the built-in text.
        assertThat((Map<String, Object>) call("admin@test", HttpMethod.PUT, "/config", setup()).getBody().get("moreTexts")).containsOnlyKeys("ne", "bn");
        assertThat((Map<String, Object>) call("admin@test", HttpMethod.PUT, "/config", setup("moreTexts", Map.of("ne", Map.of("disclosure", "", "emergency", " ")))).getBody()
                .get("moreTexts")).containsOnlyKeys("bn");
        assertThat(jdbc.queryForList("SELECT array_to_string(fields, ',') FROM acmedata.settings_audit WHERE area = 'ai' ORDER BY id", String.class))
                .anyMatch(f -> f.contains("texts_ne") && f.contains("texts_bn")).noneMatch(f -> f.contains("112"));

        assertError(call("admin@test", HttpMethod.PUT, "/config", setup("moreTexts", Map.of("xx", Map.of("emergency", "112")))), 400, "unknown_language");
        assertError(call("admin@test", HttpMethod.PUT, "/config", setup("moreTexts", Map.of("ne", Map.of("emergency", "x".repeat(501))))), 400, "text_too_long");
    }

    @Test
    void aProviderFailureIsNeverTakenForTheUsersOwnSignInEnding() {
        call("admin@test", HttpMethod.PUT, "/config", setup());
        when(gateway.generate(any(), any())).thenThrow(new AiCallException(AiCallException.Code.INVALID_KEY, "HTTP 401"));
        assertError(call("manager@test", HttpMethod.POST, "/playground", chat("Hi")), 502, "invalid_key");
    }

    @Test
    void badChatsAreRefusedBeforeAnyModelCall() {
        call("admin@test", HttpMethod.PUT, "/config", setup());
        assertError(call("manager@test", HttpMethod.POST, "/playground", chat("Hi", "Hello")), 400, "bad_messages");
        assertError(call("manager@test", HttpMethod.POST, "/playground", chat("x".repeat(2001))), 400, "bad_messages");
        Map<String, Object> otherBranch = chat("Hi");
        otherBranch.put("branchId", "00000000-0000-0000-0000-000000000001");
        assertError(call("manager@test", HttpMethod.POST, "/playground", otherBranch), 400, "unknown_branch");
        Map<String, Object> otherLanguage = chat("Hi");
        otherLanguage.put("language", "xx");
        assertError(call("manager@test", HttpMethod.POST, "/playground", otherLanguage), 400, "unknown_language");
        verify(gateway, never()).generate(any(), any());
    }

    @Test
    void removingTheSetupStopsTheAgent() {
        call("admin@test", HttpMethod.PUT, "/config", setup());
        assertThat(call("admin@test", HttpMethod.DELETE, "/config", null).getStatusCode().value()).isEqualTo(204);
        assertError(call("manager@test", HttpMethod.POST, "/playground", chat("Hi")), 409, "ai_not_configured");
    }
}
