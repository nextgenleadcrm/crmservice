package com.kvs.crm.ai.autoreply;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.messaging.JobContext;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.ai.config.AiRateLimiter;
import com.kvs.crm.ai.provider.AiCallException;
import com.kvs.crm.ai.provider.AiGateway;
import com.kvs.crm.ai.provider.AiPrompt;
import com.kvs.crm.ai.provider.AiRawAnswer;
import com.kvs.crm.ai.provider.AiRawAnswer.Stop;
import com.kvs.crm.ai.provider.AiRawAnswer.Usage;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.channel.service.SettingsRateLimiter;
import com.kvs.crm.channel.service.WhatsAppClient;
import com.kvs.crm.channel.service.WhatsAppInboundProcessor;
import com.kvs.crm.inbox.service.OutboundMessageService;
import com.kvs.crm.routing.service.QueueDrain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Timestamp;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.kvs.crm.TestClockConfig.MONDAY_11_IST;
import static com.kvs.crm.routing.RoutingFixtures.MAIN_BRANCH;
import static com.kvs.crm.routing.RoutingFixtures.MANAGER;
import static com.kvs.crm.routing.RoutingFixtures.RAVI;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static com.kvs.crm.routing.RoutingFixtures.cleanLeads;
import static com.kvs.crm.routing.RoutingFixtures.contact;
import static com.kvs.crm.routing.RoutingFixtures.lead;
import static com.kvs.crm.routing.RoutingFixtures.nextPhone;
import static com.kvs.crm.routing.RoutingFixtures.owns;
import static com.kvs.crm.routing.RoutingFixtures.tenantNumber;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The agent's own replies (plan 21, phase 4), with a stub model and a stub WhatsApp. The clock says Monday 11:00 IST. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(com.kvs.crm.TestClockConfig.class)
class AutoReplyIT {

    static final String PNID = "1234567890";
    static final String DISCLOSURE = "automated assistant";
    static final String HANDOVER = "Thank you for your message. Our team will reply to you here as soon as possible.";

    @Autowired TestRestTemplate rest;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired AutoReplyJob job;
    @Autowired AiRateLimiter limiter;
    @Autowired SettingsRateLimiter settingsLimiter;
    @Autowired WhatsAppInboundProcessor inbound;
    @Autowired OutboundMessageService outbound;
    @Autowired QueueDrain drain;
    @MockBean AiGateway gateway;
    @MockBean WhatsAppClient whatsapp;

    final AtomicInteger sent = new AtomicInteger();
    UUID contact;
    UUID conversation;
    UUID deal;
    List<Map<String, Object>> shifts;

    @BeforeEach
    void setUp() {
        shifts = jdbc.queryForList("SELECT * FROM acmedata.rep_shift");
        clean();
        tenantNumber(jdbc, PNID, true);
        contact = contact(jdbc, nextPhone(), null);
        conversation = jdbc.queryForObject("INSERT INTO acmedata.conversations (tenant_id, contact_id, branch_id, phone_number_id, last_inbound_at) "
                + "VALUES (?, ?, ?, ?, ?) RETURNING id", UUID.class, TENANT, contact, MAIN_BRANCH, PNID, at(0));
        deal = lead(jdbc, contact, null);
        jdbc.update("UPDATE acmedata.deals SET conversation_id = ? WHERE id = ?", conversation, deal);
        jdbc.update("INSERT INTO acmedata.lead_routing (deal_id, tenant_id, queued_at, sla_due_at) VALUES (?, ?, ?, ?)", deal, TENANT, at(0), at(300));
        when(whatsapp.sendText(any(), any(), any())).thenAnswer(i -> "wamid.ai." + UUID.randomUUID() + sent.incrementAndGet());
        assertThat(save("indiaConfirmed", true, "enabled", true, "autoReply", true).getBody()).containsEntry("autoReply", true);
        modelSays("reply", "We are open 10 to 7.", "none");
    }

    @AfterEach
    void tearDown() {
        clean();
        jdbc.update("DELETE FROM acmedata.rep_shift");
        for (Map<String, Object> s : shifts) {
            jdbc.update("INSERT INTO acmedata.rep_shift (id, tenant_id, user_id, day_of_week, start_time, end_time) VALUES (?, ?, ?, ?, ?, ?)",
                    s.get("id"), s.get("tenant_id"), s.get("user_id"), s.get("day_of_week"), s.get("start_time"), s.get("end_time"));
        }
    }

    private void clean() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM acmedata.job");
        jdbc.update("DELETE FROM acmedata.ai_config");
        jdbc.update("DELETE FROM acmedata.ai_usage_log");
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'ai'");
        limiter.reset();
        settingsLimiter.reset();
    }

    // ----- helpers -----

    private static Timestamp at(int seconds) {
        return Timestamp.from(MONDAY_11_IST.plusSeconds(seconds));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ResponseEntity<Map<String, Object>> call(String who, HttpMethod method, String path, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(auth.login(who, "Password@123").accessToken());
        headers.setContentType(MediaType.APPLICATION_JSON);
        return (ResponseEntity) rest.exchange("/api/v1" + path, method, new HttpEntity<>(body, headers), Map.class);
    }

    private ResponseEntity<Map<String, Object>> save(Object... overrides) {
        Map<String, Object> body = new HashMap<>(Map.of("provider", "BEDROCK", "model", "in.anthropic.claude-haiku-5-5", "apiKey", "sk-auto-it"));
        for (int i = 0; i < overrides.length; i += 2) {
            body.put((String) overrides[i], overrides[i + 1]);
        }
        return call("admin@test", HttpMethod.PUT, "/ai/config", body);
    }

    private UUID says(String who, String text, int seconds) {
        return jdbc.queryForObject("INSERT INTO acmedata.messages (tenant_id, conversation_id, sender_type, content_text, message_id, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?) RETURNING id", UUID.class, TENANT, conversation, who, text, "wamid.in." + UUID.randomUUID(), at(seconds));
    }

    private static AiRawAnswer raw(String action, String reply, String reason) {
        return new AiRawAnswer(Stop.DONE, "{\"action\":\"%s\",\"reply\":\"%s\",\"reason\":\"%s\",\"language\":\"en\"}".formatted(action, reply, reason),
                new Usage(100, 20, 5, 900));
    }

    private void modelSays(String action, String reply, String reason) {
        when(gateway.generate(any(), any())).thenReturn(raw(action, reply, reason));
    }

    /** The model's answer, and what happens in the CRM while it thinks */
    private void whileTheModelThinks(String action, Runnable event) {
        // doAnswer: when(...) would run the event of an earlier stub
        doAnswer(i -> {
            event.run();
            return raw(action, "We are open 10 to 7.", "none");
        }).when(gateway).generate(any(), any());
    }

    private void run(UUID message) {
        run(new AutoReplyJob.Payload(message.toString(), 0));
    }

    private void run(AutoReplyJob.Payload payload) {
        TenantContext.runAs(TENANT, () -> job.run(new JobContext() {
            @Override public UUID jobId() { return UUID.randomUUID(); }
            @Override public String tenantId() { return TENANT; }
            @Override public String createdBy() { return null; }
            @Override public int attempt() { return 1; }
            @Override public <T> T payload(Class<T> type) { return type.cast(payload); }
            @Override public void progress(int done, int total) { }
            @Override public void result(Object result) { }
        }));
    }

    /** The texts WhatsApp got, in order */
    private List<String> texts() {
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(whatsapp, org.mockito.Mockito.atLeast(0)).sendText(any(), any(), body.capture());
        return body.getAllValues();
    }

    private Map<String, Object> state() {
        return jdbc.queryForMap("SELECT ai_paused, ai_paused_reason, ai_handoff_reason, ai_reply_count FROM acmedata.conversations WHERE id = ?", conversation);
    }

    private List<String> outcomes() {
        return jdbc.queryForList("SELECT outcome FROM acmedata.ai_usage_log WHERE mode = 'AUTO_REPLY' ORDER BY id", String.class);
    }

    private int alerts(String type) {
        return jdbc.queryForObject("SELECT count(*) FROM acmedata.alert WHERE type = ?", Integer.class, type);
    }

    private void shift(UUID rep, boolean on) {
        jdbc.update("DELETE FROM acmedata.rep_shift WHERE user_id = ?", rep);
        if (on) {
            jdbc.update("INSERT INTO acmedata.rep_shift (tenant_id, user_id, day_of_week, start_time, end_time) VALUES (?, ?, 1, '10:00', '19:00')", TENANT, rep);
        }
    }

    // ----- a waiting lead gets an answer -----

    @Test
    void aQueuedLeadGetsOneReplyThatSaysItIsAutomated() {
        UUID first = says("customer", "Timings?", 0);
        run(first);
        run(first); // the job again, as after a crash
        assertThat(texts()).singleElement().asString().contains(DISCLOSURE).endsWith("We are open 10 to 7.");
        verify(whatsapp).showTyping(eq(PNID), anyString());
        assertThat(jdbc.queryForMap("SELECT sender_type, ai_generated FROM acmedata.messages WHERE sender_type = 'bot'"))
                .containsEntry("ai_generated", true);
        // Not a person's first reply: the clock for the rep goes on
        assertThat(jdbc.queryForObject("SELECT first_response_at IS NULL FROM acmedata.deals WHERE id = ?", Boolean.class, deal)).isTrue();
        assertThat(jdbc.queryForObject("SELECT sla_due_at IS NOT NULL FROM acmedata.lead_routing WHERE deal_id = ?", Boolean.class, deal)).isTrue();

        run(says("customer", "And on Sunday?", 60));
        assertThat(texts().get(1)).isEqualTo("We are open 10 to 7.");
        assertThat(state()).containsEntry("ai_reply_count", 2).containsEntry("ai_paused", false);
        assertThat(outcomes()).containsExactly("REPLIED", "REPLIED");
    }

    @Test
    void theReplyIsInTheLanguageTheCustomerChoseNotTheOneTheyWriteIn() {
        jdbc.update("UPDATE acmedata.contacts SET language = 'ne' WHERE id = ?", contact);
        run(says("customer", "Timings?", 0));
        ArgumentCaptor<AiPrompt> prompt = ArgumentCaptor.forClass(AiPrompt.class);
        verify(gateway).generate(any(), prompt.capture());
        assertThat(prompt.getValue().dynamicSystem()).contains("Write the reply in Nepali");
        // The fixed line as well, though the model says the message is in English
        assertThat(texts()).singleElement().asString().contains("स्वचालित सहायक").doesNotContain(DISCLOSURE);
    }

    @Test
    void aFailedSendIsNeverTriedAgain() {
        UUID message = says("customer", "Timings?", 0);
        doThrow(new IllegalStateException("Meta is down")).when(whatsapp).sendText(any(), any(), any());
        doThrow(new IllegalStateException("Meta is down")).when(whatsapp).showTyping(any(), any());
        run(message);
        run(message);
        verify(whatsapp, times(1)).sendText(any(), any(), any());
        verify(gateway, times(1)).generate(any(), any());
        // The customer never saw the first one, so the next still says it is automated
        org.mockito.Mockito.doReturn("wamid.ai.later").when(whatsapp).sendText(any(), any(), any());
        run(says("customer", "Hello?", 5));
        assertThat(texts().get(1)).contains(DISCLOSURE);
    }

    @Test
    void aProviderFailureLeavesTheLeadToAPerson() {
        when(gateway.generate(any(), any())).thenThrow(new AiCallException(AiCallException.Code.TIMEOUT, null));
        run(says("customer", "Timings?", 0));
        assertThat(texts()).isEmpty();
        assertThat(outcomes()).containsExactly("ERROR");
        assertThat(state()).containsEntry("ai_paused", false);
    }

    // ----- a person comes first -----

    @Test
    void anOwnerInShiftKeepsTheAgentQuietAndOneOffShiftDoesNot() {
        owns(jdbc, deal, RAVI);
        shift(RAVI, true);
        UUID message = says("customer", "Timings?", 0);
        run(message);
        verify(gateway, never()).generate(any(), any());

        shift(RAVI, false);
        run(message);
        assertThat(texts()).hasSize(1);
    }

    @Test
    void anAutomaticMessageFromThePhoneDoesNotSilenceTheAgent() {
        owns(jdbc, deal, RAVI);
        shift(RAVI, false);
        says("customer", "Hello", -600);
        says("phone_app", "Thank you for contacting us", -598); // the Business app's greeting

        run(says("customer", "Timings?", 0));

        verify(gateway, times(1)).generate(any(), any());
    }

    @Test
    void aPersonWhoWroteInTheLastHalfHourIsStillAnswering() {
        owns(jdbc, deal, RAVI);
        shift(RAVI, false);
        for (String person : List.of("agent", "phone_app")) {
            UUID theirs = says(person, "Hello", -29 * 60);
            run(says("customer", "Timings?", 0));
            verify(gateway, never()).generate(any(), any());
            jdbc.update("UPDATE acmedata.messages SET created_at = ? WHERE id = ?", at(-31 * 60), theirs);
        }
        run(says("customer", "Timings please?", 10));
        assertThat(texts()).hasSize(1);
    }

    @Test
    void aRepWhoTakesTheLeadDuringTheCallComesFirst() {
        shift(RAVI, true);
        whileTheModelThinks("reply", () -> owns(jdbc, deal, RAVI));
        run(says("customer", "Timings?", 0));
        assertThat(texts()).isEmpty();
        assertThat(outcomes()).containsExactly("STALE");
    }

    @Test
    void anOwnerWhoseShiftStartsDuringTheCallComesFirst() {
        owns(jdbc, deal, RAVI);
        shift(RAVI, false);
        whileTheModelThinks("reply", () -> shift(RAVI, true));
        run(says("customer", "Timings?", 0));
        assertThat(texts()).isEmpty();
        assertThat(outcomes()).containsExactly("STALE");
    }

    @Test
    void anotherOffShiftOwnerDuringTheCallGetsNoOldAnswer() {
        shift(RAVI, false);
        whileTheModelThinks("handoff", () -> owns(jdbc, deal, RAVI));
        run(says("customer", "Timings?", 0));
        assertThat(state()).containsEntry("ai_paused", false);
        assertThat(outcomes()).containsExactly("STALE");
    }

    @Test
    void theAgentStaysQuiet() {
        UUID message = says("customer", "Timings?", 0);
        Runnable quiet = () -> {
            run(message);
            verify(gateway, never()).generate(any(), any());
        };
        // in a bot session
        jdbc.update("INSERT INTO acmedata.bot_session (contact_id, tenant_id, deal_id, step) VALUES (?, ?, ?, 'ASK_LANGUAGE')", contact, TENANT, deal);
        quiet.run();
        jdbc.update("UPDATE acmedata.bot_session SET step = 'DONE'");
        // in a flow
        UUID flow = jdbc.queryForObject("INSERT INTO acmedata.flow (tenant_id, name, trigger_type) VALUES (?, 'auto-reply-it', 'MANUAL') RETURNING id",
                UUID.class, TENANT);
        jdbc.update("INSERT INTO acmedata.flow_run (tenant_id, flow_id, flow_version, contact_id, deal_id) VALUES (?, ?, 1, ?, ?)",
                TENANT, flow, contact, deal);
        quiet.run();
        jdbc.update("DELETE FROM acmedata.flow_run");
        jdbc.update("DELETE FROM acmedata.flow WHERE id = ?", flow);
        // outside the 24-hour window
        jdbc.update("UPDATE acmedata.conversations SET last_inbound_at = ?", at(-25 * 3600));
        quiet.run();
        jdbc.update("UPDATE acmedata.conversations SET last_inbound_at = ?", at(0));
        // on a number that answers first on the phone app
        jdbc.update("UPDATE acmedata.whatsapp_config SET coexistence = true, answers_first = 'PHONE_APP' WHERE phone_number_id = ?", PNID);
        try {
            quiet.run();
        } finally {
            jdbc.update("UPDATE acmedata.whatsapp_config SET coexistence = false, answers_first = 'LEAD_DESK' WHERE phone_number_id = ?", PNID);
        }
        // on a closed lead
        jdbc.update("UPDATE acmedata.deals SET status = 'won', closed_at = now()");
        quiet.run();
        jdbc.update("UPDATE acmedata.deals SET status = 'open', closed_at = NULL");
        // a file
        jdbc.update("UPDATE acmedata.messages SET content_type = 'image'");
        quiet.run();
        jdbc.update("UPDATE acmedata.messages SET content_type = 'text'");
        // switched off
        save("autoReply", false);
        quiet.run();
        save("enabled", false);
        quiet.run();
        save("indiaConfirmed", false, "enabled", true, "autoReply", true); // the confirmation is optional
        run(message);
        assertThat(texts()).hasSize(1); // and none of the above was why
    }

    // ----- two messages -----

    @Test
    void twoMessagesAtOnceGetOneReply() {
        UUID first = says("customer", "Hi", 0);
        UUID second = says("customer", "Timings?", 1);
        run(first);
        run(second);
        assertThat(texts()).hasSize(1);
        verify(gateway, times(1)).generate(any(), any());
    }

    @Test
    void aMessageDuringTheCallMakesTheAnswerStale() {
        whileTheModelThinks("reply", () -> says("customer", "I mean on Sunday", 5));
        run(says("customer", "Timings?", 0));
        assertThat(texts()).isEmpty();
        assertThat(outcomes()).containsExactly("STALE");
        // A kind of message we don't support has no job of its own, so it does not stop the answer
        jdbc.update("DELETE FROM acmedata.messages");
        whileTheModelThinks("reply", () -> says("customer", "[location message]", 5));
        run(says("customer", "Timings?", 0));
        assertThat(texts()).hasSize(1);
    }

    // ----- to a person -----

    @Test
    void aHandoffTellsTheCustomerOnceAndPausesUntilAPersonWrites() {
        modelSays("handoff", "Take two", "medical");
        UUID message = says("customer", "Which medicine?", 0);
        run(message);
        run(message);
        assertThat(texts()).containsExactly(HANDOVER); // the fixed text, never the model's words
        assertThat(jdbc.queryForObject("SELECT first_response_at IS NULL FROM acmedata.deals WHERE id = ?", Boolean.class, deal)).isTrue();
        assertThat(state()).containsEntry("ai_paused", true).containsEntry("ai_paused_reason", "HANDOFF").containsEntry("ai_handoff_reason", "medical");
        assertThat(jdbc.queryForObject("SELECT queued_at IS NOT NULL FROM acmedata.lead_routing WHERE deal_id = ?", Boolean.class, deal)).isTrue();
        run(says("customer", "Hello?", 5));
        verify(gateway, times(1)).generate(any(), any());

        send("A doctor will call you");
        assertThat(state()).containsEntry("ai_paused", false).containsEntry("ai_paused_reason", null).containsEntry("ai_handoff_reason", null)
                .containsEntry("ai_reply_count", 0);
    }

    @Test
    void theHandoverTextIsInTheLanguageOfTheConversation() {
        // Not chosen: what the model names
        when(gateway.generate(any(), any())).thenReturn(new AiRawAnswer(Stop.DONE,
                "{\"action\":\"reply\",\"reply\":\"हाँ\",\"reason\":\"none\",\"language\":\"hi\"}", new Usage(1, 1, 0, 0)));
        save("maxRepliesPerLead", 1);
        run(says("customer", "समय क्या है?", 0));
        // The limit asks no model: the language of the agent's own earlier reply
        run(says("customer", "ok", 5));
        assertThat(texts().get(1)).startsWith("आपके संदेश के लिए धन्यवाद");
        verify(gateway, times(1)).generate(any(), any());

        // Chosen: that one, though the model says English
        jdbc.update("UPDATE acmedata.contacts SET language = 'ne' WHERE id = ?", contact);
        call("manager@test", HttpMethod.POST, "/leads/" + deal + "/ai/resume", null);
        modelSays("handoff", "", "medical");
        run(says("customer", "Which medicine?", 10));
        assertThat(texts().get(2)).startsWith("तपाईंको सन्देशका लागि धन्यवाद");
    }

    @Test
    void aHandoverTextThatCannotBeSentStillLeavesTheLeadToAPerson() {
        doThrow(new IllegalStateException("Meta is down")).when(whatsapp).sendText(any(), any(), any());
        modelSays("handoff", "", "medical");
        run(says("customer", "Which medicine?", 0));
        assertThat(state()).containsEntry("ai_paused_reason", "HANDOFF").containsEntry("ai_handoff_reason", "medical");
    }

    private void send(String text) {
        TenantContext.runAs(TENANT, () -> outbound.sendText(conversation, new OutboundMessageService.Caller(MANAGER, "MANAGER"), text));
    }

    @Test
    void aPersonsMessageStartsTheCountAgainButKeepsAManagersPause() {
        run(says("customer", "Timings?", 0));
        send("Hello");
        assertThat(state()).containsEntry("ai_reply_count", 0);
        assertThat(call("manager@test", HttpMethod.POST, "/leads/" + deal + "/ai/pause", null).getBody())
                .containsEntry("paused", true).containsEntry("pausedReason", "MANAGER").containsEntry("waiting", false);
        send("Hello again");
        assertThat(state()).containsEntry("ai_paused", true).containsEntry("ai_paused_reason", "MANAGER");
        jdbc.update("DELETE FROM acmedata.messages WHERE sender_type = 'agent'");
        run(says("customer", "Hello?", 5));
        verify(gateway, times(1)).generate(any(), any());

        assertThat(call("manager@test", HttpMethod.POST, "/leads/" + deal + "/ai/resume", null).getBody())
                .containsEntry("paused", false).containsEntry("waiting", true).containsEntry("on", true);
        assertThat(call("rep1@test", HttpMethod.POST, "/leads/" + deal + "/ai/pause", null).getStatusCode().value()).isEqualTo(403);
        assertThat(call("rep1@test", HttpMethod.GET, "/leads/" + deal + "/ai", null).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void afterTheLastAllowedReplyAPersonTakesOver() {
        save("maxRepliesPerLead", 1);
        run(says("customer", "Timings?", 0));
        run(says("customer", "Fees?", 5));
        assertThat(texts()).hasSize(2).last().isEqualTo(HANDOVER);
        verify(gateway, times(1)).generate(any(), any()); // the second message costs nothing
        assertThat(state()).containsEntry("ai_paused_reason", "HANDOFF").containsEntry("ai_handoff_reason", "reply_limit");
    }

    @Test
    void anEmergencySendsTheFixedTextAlertsAndGoesToTheFrontOfTheQueue() {
        UUID older = lead(jdbc, contact(jdbc, nextPhone(), null), null);
        jdbc.update("INSERT INTO acmedata.lead_routing (deal_id, tenant_id, queued_at) VALUES (?, ?, ?)", older, TENANT, at(-3600));
        // Another text during the call has its own job, but an emergency is never dropped for it
        whileTheModelThinks("emergency", () -> says("customer", "hello??", 5));
        UUID message = says("customer", "My father has chest pain", 0);
        run(message);
        run(message);
        assertThat(texts()).singleElement().asString().contains("112").doesNotContain(DISCLOSURE);
        assertThat(alerts("AI_EMERGENCY")).isEqualTo(1);
        assertThat(state()).containsEntry("ai_paused", true).containsEntry("ai_handoff_reason", "emergency");
        assertThat(jdbc.queryForList("SELECT deal_id FROM acmedata.lead_routing ORDER BY queued_at", UUID.class)).containsExactly(deal, older);
        assertThat(outcomes()).containsExactly("EMERGENCY");
        assertThat(jdbc.queryForObject("SELECT message FROM acmedata.alert", String.class)).doesNotContain("chest");
    }

    @Test
    void anEmergencyAlertsEvenWhenTheTextCannotBeSent() {
        doThrow(new IllegalStateException("Meta is down")).when(whatsapp).sendText(any(), any(), any());
        modelSays("emergency", "", "medical");
        run(says("customer", "Chest pain", 0));
        assertThat(alerts("AI_EMERGENCY")).isEqualTo(1);
    }

    // ----- limits -----

    @Test
    void theDailyLimitStopsRepliesWithOneAlert() {
        save("dailyTokenCap", 1000);
        run(says("customer", "Timings?", 0)); // 1,025 tokens
        run(says("customer", "Fees?", 5));
        run(says("customer", "Hello?", 10));
        assertThat(texts()).hasSize(1);
        assertThat(alerts("AI_LIMIT")).isEqualTo(1);
        // Yesterday's tokens don't count: it is 11:00 in India
        jdbc.update("UPDATE acmedata.ai_usage_log SET created_at = ?", at(-12 * 3600));
        run(says("customer", "Fees please?", 15));
        assertThat(texts()).hasSize(2);
    }

    @Test
    void aMessageThatFindsTheMinuteFullWaitsInTheQueue() {
        for (int i = 0; i < 30; i++) {
            limiter.check("auto-reply:" + TENANT, 30);
        }
        UUID message = says("customer", "Timings?", 0);
        run(message);
        assertThat(texts()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT payload->>'waits' FROM acmedata.job WHERE job_type = 'ai.auto-reply' AND run_after > now()", String.class)).isEqualTo("1");
        limiter.reset(); // a minute later
        run(message);
        assertThat(texts()).hasSize(1);
    }

    @Test
    void onlyAFewCallsRunAtOnceAndTheOthersWaitInTheQueue() throws Exception {
        CountDownLatch thinking = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        when(gateway.generate(any(), any())).thenAnswer(i -> {
            thinking.countDown();
            release.await(20, TimeUnit.SECONDS);
            return raw("reply", "Yes", "none");
        });
        UUID message = says("customer", "Timings?", 0);
        List<Thread> threads = java.util.stream.IntStream.range(0, 4).mapToObj(i -> Thread.ofPlatform().start(() -> run(message))).toList();
        assertThat(thinking.await(20, TimeUnit.SECONDS)).isTrue();
        run(message);
        assertThat(jdbc.queryForObject("SELECT payload->>'waits' FROM acmedata.job WHERE job_type = 'ai.auto-reply' AND run_after > now()", String.class)).isEqualTo("1");
        run(new AutoReplyJob.Payload(message.toString(), 40)); // too long in line: it gives up
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.job", Integer.class)).isEqualTo(1);
        release.countDown();
        for (Thread t : threads) {
            t.join(20_000);
        }
        assertThat(texts()).hasSize(1); // four at the same time, and one claim
    }

    @Test
    void theSetupChecksTheSwitchesAndLimits() {
        assertThat(save("maxRepliesPerLead", 11).getBody()).containsEntry("error", "bad_cap");
        assertThat(save("maxRepliesPerLead", 0).getBody()).containsEntry("error", "bad_cap");
        assertThat(save("dailyTokenCap", -1).getBody()).containsEntry("error", "bad_cap");
        assertThat(save("dailyTokenCap", 5000).getBody()).containsEntry("dailyTokenCap", 5000).containsEntry("autoReply", true);
        assertThat(save("dailyTokenCap", 0).getBody()).containsEntry("dailyTokenCap", null).containsEntry("maxRepliesPerLead", 3);
        assertThat(save("enabled", false).getBody()).containsEntry("autoReply", false);
        assertThat(save("autoReply", true).getBody()).containsEntry("error", "ai_off");
        assertThat(call("rep1@test", HttpMethod.GET, "/ai/status", null).getBody()).containsEntry("autoReply", false);
    }

    // ----- from the webhook -----

    private void receive(String type, String id, String text) throws Exception {
        String phone = jdbc.queryForObject("SELECT phone FROM acmedata.contacts WHERE id = ?", String.class, contact).substring(1);
        String message = "{\"from\":\"%s\",\"id\":\"%s\",\"type\":\"%s\",\"text\":{\"body\":\"%s\"}}".formatted(phone, id, type, text);
        var node = json.readTree(message);
        TenantContext.runAs(TENANT, () -> inbound.inbound(node, "Asha", PNID));
    }

    private List<String> queuedFor() {
        return jdbc.queryForList("SELECT idempotency_key FROM acmedata.job WHERE job_type = 'ai.auto-reply'", String.class);
    }

    @Test
    void onlyATextQueuesAJobAndOnlyOnce() throws Exception {
        receive("text", "wamid.t1", "Timings?");
        receive("text", "wamid.t1", "Timings?");
        receive("location", "wamid.t2", "");
        receive("text", "wamid.t3", "STOP");
        assertThat(queuedFor()).containsExactly("wamid.t1");
        save("autoReply", false);
        receive("text", "wamid.t4", "Fees?");
        assertThat(queuedFor()).containsExactly("wamid.t1");
    }

    @Test
    void aNewLeadStartsTheCountAgain() throws Exception {
        jdbc.update("UPDATE acmedata.conversations SET ai_reply_count = 3, ai_paused = true, ai_paused_reason = 'HANDOFF', ai_handoff_reason = 'medical'");
        jdbc.update("UPDATE acmedata.deals SET status = 'won', closed_at = now() WHERE id = ?", deal);
        receive("text", "wamid.n1", "Hello again");
        assertThat(state()).containsEntry("ai_reply_count", 0).containsEntry("ai_paused", false).containsEntry("ai_handoff_reason", null);
    }

    @Test
    void anAnsweredLeadStillGoesToTheFirstFreeRepOnce() {
        run(says("customer", "Timings?", 0));
        shift(RAVI, true);
        TenantContext.runAs(TENANT, () -> {
            drain.drain(MONDAY_11_IST);
            drain.drain(MONDAY_11_IST);
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.assignment WHERE deal_id = ? AND to_user_id IS NOT NULL", Integer.class, deal)).isEqualTo(1);
        run(says("customer", "Fees?", 5));
        assertThat(texts()).hasSize(1); // a rep in shift has it now
    }
}
