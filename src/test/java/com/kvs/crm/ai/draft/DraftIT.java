package com.kvs.crm.ai.draft;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kvs.crm.ai.config.AiRateLimiter;
import com.kvs.crm.ai.provider.AiCallException;
import com.kvs.crm.ai.provider.AiGateway;
import com.kvs.crm.ai.provider.AiPrompt;
import com.kvs.crm.ai.provider.AiPrompt.Turn;
import com.kvs.crm.ai.provider.AiRawAnswer;
import com.kvs.crm.ai.provider.AiRawAnswer.Stop;
import com.kvs.crm.ai.provider.AiRawAnswer.Usage;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.channel.service.SettingsRateLimiter;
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
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.MAIN_BRANCH;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static com.kvs.crm.routing.RoutingFixtures.cleanLeads;
import static com.kvs.crm.routing.RoutingFixtures.contact;
import static com.kvs.crm.routing.RoutingFixtures.lead;
import static com.kvs.crm.routing.RoutingFixtures.owns;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Draft with AI and the usage figures over HTTP, with a stub model */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class DraftIT {

    static final String PHONE = "+919900000741";

    @Autowired TestRestTemplate rest;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired java.time.Clock clock;
    @Autowired AiRateLimiter limiter;
    @Autowired SettingsRateLimiter settingsLimiter;
    @MockBean AiGateway gateway;

    UUID deal;
    UUID conversation;

    @BeforeEach
    void setUp() {
        clean();
        UUID contact = contact(jdbc, PHONE, null); // named "Test +919900000741"
        conversation = jdbc.queryForObject("INSERT INTO acmedata.conversations (tenant_id, contact_id, branch_id, last_inbound_at) "
                + "VALUES (?, ?, ?, now()) RETURNING id", UUID.class, TENANT, contact, MAIN_BRANCH);
        deal = lead(jdbc, contact, null);
        jdbc.update("UPDATE acmedata.deals SET conversation_id = ? WHERE id = ?", conversation, deal);
        owns(jdbc, deal, userId("rep1@test"));
    }

    @AfterEach
    void clean() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM acmedata.ai_config");
        jdbc.update("DELETE FROM acmedata.ai_usage_log");
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'ai'");
        limiter.reset();
        settingsLimiter.reset();
    }

    private UUID userId(String email) {
        return jdbc.queryForObject("SELECT id FROM common.users WHERE email = ?", UUID.class, email);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ResponseEntity<Map<String, Object>> call(String who, HttpMethod method, String path, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(auth.login(who, "Password@123").accessToken());
        headers.setContentType(MediaType.APPLICATION_JSON);
        return (ResponseEntity) rest.exchange("/api/v1" + path, method, new HttpEntity<>(body, headers), Map.class);
    }

    private ResponseEntity<Map<String, Object>> draft(String who) {
        return call(who, HttpMethod.POST, "/leads/" + deal + "/ai/draft", null);
    }

    private ResponseEntity<Map<String, Object>> save(Object... overrides) {
        Map<String, Object> body = new HashMap<>(Map.of("provider", "BEDROCK", "model", "in.anthropic.claude-haiku-5-5", "apiKey", "sk-draft-it"));
        for (int i = 0; i < overrides.length; i += 2) {
            body.put((String) overrides[i], overrides[i + 1]);
        }
        return call("admin@test", HttpMethod.PUT, "/ai/config", body);
    }

    private void switchOn() {
        assertThat(save("indiaConfirmed", true, "enabled", true).getBody()).containsEntry("enabled", true);
    }

    private void says(String who, String text, int secondsAgo) {
        jdbc.update("INSERT INTO acmedata.messages (tenant_id, conversation_id, sender_type, content_text, created_at) "
                + "VALUES (?, ?, ?, ?, now() - make_interval(secs => ?))", TENANT, conversation, who, text, secondsAgo);
    }

    private void modelSays(String action, String reply, String reason) {
        when(gateway.generate(any(), any())).thenReturn(new AiRawAnswer(Stop.DONE,
                "{\"action\":\"%s\",\"reply\":\"%s\",\"reason\":\"%s\",\"language\":\"en\"}".formatted(action, reply, reason),
                new Usage(100, 20, 5, 900)));
    }

    private void assertError(ResponseEntity<Map<String, Object>> response, int status, String code) {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(response.getBody()).containsEntry("error", code);
    }

    @Test
    void theOwnerAndManagersGetADraftAndNothingIsSent() {
        switchOn();
        says("customer", "Hi, this is Test " + PHONE, 60);
        says("bot", "Hello Test " + PHONE, 50);
        says("customer", "What are your timings?", 40);
        says("bot", "Our team will reply soon", 30);
        modelSays("reply", "We are open 10 to 7.", "none");

        for (String who : List.of("rep1@test", "manager@test")) {
            // No line that says it is automated: the rep sends it as their own
            assertThat(draft(who).getBody()).containsEntry("action", "REPLY").containsEntry("draft", "We are open 10 to 7.");
        }
        ArgumentCaptor<AiPrompt> prompt = ArgumentCaptor.forClass(AiPrompt.class);
        verify(gateway, org.mockito.Mockito.times(2)).generate(any(), prompt.capture());
        assertThat(prompt.getValue().turns()).extracting(Turn::text)
                .containsExactly("Hi, this is [removed]", "Hello [removed]", "What are your timings?");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.messages", Integer.class)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT first_response_at IS NULL FROM acmedata.deals WHERE id = ?", Boolean.class, deal)).isTrue();
        assertThat(jdbc.queryForList("SELECT mode, outcome, deal_id, user_id, input_tokens, cache_read_tokens FROM acmedata.ai_usage_log ORDER BY id").get(0))
                .containsEntry("mode", "DRAFT").containsEntry("outcome", "REPLIED").containsEntry("deal_id", deal)
                .containsEntry("user_id", userId("rep1@test")).containsEntry("input_tokens", 100L).containsEntry("cache_read_tokens", 900L);
    }

    @Test
    void anotherRepsLeadIsNotFound() {
        switchOn();
        says("customer", "Hi", 5);
        owns(jdbc, deal, userId("manager@test"));
        assertThat(draft("rep1@test").getStatusCode().value()).isEqualTo(404); // as every other lead endpoint: not revealed
        verify(gateway, never()).generate(any(), any());
    }

    @Test
    void nothingReachesTheProviderBeforeTheSwitch() {
        says("customer", "Hi", 5);
        assertError(draft("rep1@test"), 409, "ai_not_configured");
        save();
        assertError(draft("rep1@test"), 409, "ai_off");
        assertThat(call("rep1@test", HttpMethod.GET, "/ai/status", null).getBody()).containsEntry("drafts", false);

        switchOn();
        assertThat(call("rep1@test", HttpMethod.GET, "/ai/status", null).getBody()).containsEntry("drafts", true);
        // Another field keeps it on; another model is off until it is switched on
        assertThat(save("businessContext", "Open daily").getBody()).containsEntry("enabled", true);
        assertThat(save("model", "global.anthropic.claude-haiku-5-5").getBody()).containsEntry("enabled", false);
        assertError(draft("rep1@test"), 409, "ai_off");
        verify(gateway, never()).generate(any(), any());
    }

    @Test
    void theIndiaConfirmationIsOptional() {
        says("customer", "Hi", 5);
        // A route that can't be confirmed can still be switched on
        assertThat(save("provider", "GEMINI", "model", "", "enabled", true, "autoReply", true).getBody())
                .containsEntry("indiaRoute", "NOT_AVAILABLE").containsEntry("indiaConfirmedAt", null)
                .containsEntry("enabled", true).containsEntry("autoReply", true);
        assertThat(call("rep1@test", HttpMethod.GET, "/ai/status", null).getBody()).containsEntry("drafts", true).containsEntry("autoReply", true);
        modelSays("reply", "We are open 10 to 7.", "none");
        assertThat(draft("rep1@test").getBody()).containsEntry("draft", "We are open 10 to 7.");
        // Giving it and taking it back changes no switch
        switchOn();
        assertThat(save("indiaConfirmed", false).getBody()).containsEntry("indiaConfirmedAt", null).containsEntry("enabled", true);
    }

    @Test
    void aLeadWithNothingToAnswerCostsNothing() {
        switchOn();
        assertError(draft("rep1@test"), 409, "no_messages");
        says("customer", "Timings?", 20);
        says("agent", "10 to 7", 10);
        assertError(draft("rep1@test"), 409, "already_answered");
        jdbc.update("UPDATE acmedata.deals SET status = 'won', closed_at = now() WHERE id = ?", deal);
        assertError(draft("rep1@test"), 409, "lead_closed");
        jdbc.update("UPDATE acmedata.deals SET status = 'open', closed_at = NULL, conversation_id = NULL WHERE id = ?", deal);
        assertError(draft("rep1@test"), 409, "no_messages"); // a lead from a phone call
        verify(gateway, never()).generate(any(), any());
    }

    @Test
    void aPersonAnswersWhatTheAgentMayNot() {
        switchOn();
        says("customer", "Which medicine?", 5);
        modelSays("handoff", "Take two", "medical");
        assertThat(draft("rep1@test").getBody()).containsEntry("action", "HANDOFF").containsEntry("reason", "medical").containsEntry("draft", null);
        modelSays("emergency", "", "medical");
        assertThat((String) draft("rep1@test").getBody().get("draft")).contains("112");
    }

    @Test
    void aFailedCallIsCountedAndNeverLogsTheMessage() {
        switchOn();
        says("customer", "my private symptom", 5);
        when(gateway.generate(any(), any())).thenThrow(new AiCallException(AiCallException.Code.TIMEOUT, null));
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        root.addAppender(logged);
        try {
            assertError(draft("rep1@test"), 502, "ai_timeout");
        } finally {
            root.detachAppender(logged);
        }
        assertThat(jdbc.queryForObject("SELECT outcome FROM acmedata.ai_usage_log", String.class)).isEqualTo("ERROR");
        assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage).noneMatch(m -> m.contains("my private symptom"));
    }

    @Test
    void oneUserGetsTenDraftsAMinute() {
        switchOn();
        says("customer", "Hi", 5);
        modelSays("reply", "Hello", "none");
        for (int i = 0; i < 10; i++) {
            assertThat(draft("rep1@test").getStatusCode().value()).isEqualTo(200);
        }
        assertError(draft("rep1@test"), 429, "too_many_requests");
        assertThat(draft("manager@test").getStatusCode().value()).isEqualTo(200);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theUsageCountsEveryKindOfCallForAdminsOnly() {
        switchOn();
        says("customer", "Hi", 5);
        modelSays("reply", "Hello", "none");
        draft("rep1@test");
        call("admin@test", HttpMethod.POST, "/ai/playground", Map.of("messages", List.of(Map.of("role", "user", "content", "Hi"))));
        call("admin@test", HttpMethod.POST, "/ai/config/test", Map.of("provider", "BEDROCK", "model", "in.anthropic.claude-haiku-5-5"));
        jdbc.update("INSERT INTO acmedata.ai_usage_log (mode, outcome, provider, model, input_tokens, latency_ms, created_at) "
                + "VALUES ('DRAFT', 'ERROR', 'OPENAI', 'gpt-6-luna', 7, 1, ?)",
                java.sql.Timestamp.from(clock.instant().minus(java.time.Duration.ofDays(20)))); // the tests' clock is fixed

        Map<String, Object> week = call("admin@test", HttpMethod.GET, "/ai/usage?days=7", null).getBody();
        assertThat((Map<String, Object>) week.get("total")).containsEntry("calls", 3).containsEntry("inputTokens", 300).containsEntry("cacheReadTokens", 2700);
        List<Map<String, Object>> days = (List<Map<String, Object>>) week.get("byDay");
        assertThat(days).hasSize(7);
        assertThat(days.get(6)).containsEntry("calls", 3);
        assertThat(days.get(0)).containsEntry("calls", 0);
        assertThat((List<Map<String, Object>>) week.get("byMode")).extracting(l -> l.get("key")).containsExactlyInAnyOrder("DRAFT", "PLAYGROUND", "TEST_KEY");
        Map<String, Object> month = call("admin@test", HttpMethod.GET, "/ai/usage?days=30", null).getBody();
        assertThat((Map<String, Object>) month.get("total")).containsEntry("calls", 4).containsEntry("inputTokens", 307);
        assertThat((List<Map<String, Object>>) month.get("byModel")).extracting(l -> l.get("provider")).containsExactly("BEDROCK", "OPENAI");

        assertError(call("admin@test", HttpMethod.GET, "/ai/usage?days=8", null), 400, "bad_range");
        assertError(call("manager@test", HttpMethod.GET, "/ai/usage", null), 403, "admins_only");
    }
}
