package com.kvs.crm.ai.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.messaging.JobContext;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.ai.autoreply.AutoReplyJob;
import com.kvs.crm.ai.config.AiConfigService;
import com.kvs.crm.ai.config.AiRateLimiter;
import com.kvs.crm.ai.provider.AiCallException;
import com.kvs.crm.ai.provider.AiConnection;
import com.kvs.crm.ai.provider.AiGateway;
import com.kvs.crm.ai.provider.AiPrompt;
import com.kvs.crm.ai.provider.AiProviderKind;
import com.kvs.crm.ai.provider.AiRawAnswer;
import com.kvs.crm.ai.provider.AiRawAnswer.Stop;
import com.kvs.crm.ai.provider.AiRawAnswer.Usage;
import com.kvs.crm.automation.service.FlowEngine;
import com.kvs.crm.channel.service.SenderLock;
import com.kvs.crm.channel.service.WhatsAppClient;
import com.kvs.crm.channel.service.WhatsAppInboundProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.kvs.crm.TestClockConfig.MONDAY_11_IST;
import static com.kvs.crm.routing.RoutingFixtures.MAIN_BRANCH;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static com.kvs.crm.routing.RoutingFixtures.cleanLeads;
import static com.kvs.crm.routing.RoutingFixtures.contact;
import static com.kvs.crm.routing.RoutingFixtures.lead;
import static com.kvs.crm.routing.RoutingFixtures.nextPhone;
import static com.kvs.crm.routing.RoutingFixtures.tenantNumber;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A flow's ai_reply step (plan 21, phase 5), with a stub model and a stub WhatsApp: start, then the step (3 answers), then
 * "bye" and a rep, or "person" and a rep on a handoff. The customer's messages come in by the webhook's own path.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(com.kvs.crm.TestClockConfig.class)
class FlowReplyIT {

    static final String PNID = "1234567890";
    static final AiConnection CONNECTION = new AiConnection(AiProviderKind.BEDROCK, null, "in.anthropic.claude-haiku-5-5", null, "sk-flow-it");
    static final String DISCLOSURE = "automated assistant";

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired FlowEngine flows;
    @Autowired FlowReplyJob job;
    @Autowired AutoReplyJob autoReply;
    @Autowired WhatsAppInboundProcessor inbound;
    @Autowired AiRateLimiter limiter;
    @Autowired TransactionTemplate tx;
    @SpyBean AiConfigService config;
    @MockBean AiGateway gateway;
    @MockBean WhatsAppClient whatsapp;

    UUID contact;
    UUID conversation;
    UUID deal;
    UUID flow;

    @BeforeEach
    void setUp() {
        clean();
        tenantNumber(jdbc, PNID, true);
        contact = contact(jdbc, nextPhone(), null);
        conversation = jdbc.queryForObject("INSERT INTO acmedata.conversations (tenant_id, contact_id, branch_id, phone_number_id, last_inbound_at) "
                + "VALUES (?, ?, ?, ?, ?) RETURNING id", UUID.class, TENANT, contact, MAIN_BRANCH, PNID, at(0));
        deal = lead(jdbc, contact, null);
        jdbc.update("UPDATE acmedata.deals SET conversation_id = ? WHERE id = ?", conversation, deal);
        when(whatsapp.sendText(any(), any(), any())).thenAnswer(i -> "wamid.out." + UUID.randomUUID());
        when(whatsapp.sendButtons(any(), any(), any(), any())).thenAnswer(i -> "wamid.out." + UUID.randomUUID());
        jdbc.update("INSERT INTO acmedata.ai_config (tenant_id, provider, model, api_key_enc, enabled, india_confirmed_by, india_confirmed_at, updated_by) "
                + "SELECT ?, 'BEDROCK', 'in.anthropic.claude-haiku-5-5', 'x', true, id, now(), id FROM common.users WHERE email = 'admin@test'", TENANT);
        // The key is not a real cipher text: what a live setup would give
        AiConfigService.Ready ready = new AiConfigService.Ready(CONNECTION, "We are open 10 to 7.",
                com.kvs.crm.ai.prompt.AgentTexts.DEFAULTS, true, true, 5, null);
        doReturn(ready).when(config).requireLive();
        doReturn(true).when(config).isLive();
        modelSays("reply", "We are open 10 to 7.", "none");
        flow = flow("start");
        node("start", "start", "{\"next\":\"ask_ai\"}");
        node("ask_ai", "ai_reply", "{\"instructions\":\"Only about timings\",\"maxTurns\":3,\"next\":\"bye\",\"handoff_next\":\"person\"}");
        node("bye", "send_message", "{\"text\":\"Goodbye\",\"next\":\"to_rep\"}");
        node("person", "send_message", "{\"text\":\"A person will write\",\"next\":\"to_rep\"}");
        node("to_rep", "route", "{}");
    }

    @AfterEach
    void clean() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM acmedata.flow");
        jdbc.update("DELETE FROM acmedata.job");
        jdbc.update("DELETE FROM acmedata.ai_config");
        jdbc.update("DELETE FROM acmedata.ai_usage_log");
        limiter.reset();
    }

    // ----- helpers -----

    private static Timestamp at(int seconds) {
        return Timestamp.from(MONDAY_11_IST.plusSeconds(seconds));
    }

    private UUID flow(String entry) {
        return jdbc.queryForObject("INSERT INTO acmedata.flow (tenant_id, name, status, trigger_type, entry_node_key, fallback_policy) "
                + "VALUES (?, 'With the agent', 'ACTIVE', 'NEW_LEAD', ?, '{\"onUnknownReply\":\"REPROMPT\",\"timeoutMinutes\":10}') RETURNING id",
                UUID.class, TENANT, entry);
    }

    private void node(String key, String type, String config) {
        jdbc.update("INSERT INTO acmedata.flow_node (flow_id, node_key, node_type, config) VALUES (?, ?, ?, CAST(? AS jsonb))", flow, key, type, config);
    }

    private void config(String key, String patch) {
        jdbc.update("UPDATE acmedata.flow_node SET config = config || CAST(? AS jsonb) WHERE flow_id = ? AND node_key = ?", patch, flow, key);
    }

    /** The new-lead flow starts; nothing the customer wrote waits for an answer */
    private void start() {
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, MONDAY_11_IST));
    }

    private void receive(String type, String body) {
        String phone = jdbc.queryForObject("SELECT phone FROM acmedata.contacts WHERE id = ?", String.class, contact).substring(1);
        try {
            var node = json.readTree("{\"from\":\"%s\",\"id\":\"wamid.in.%s\",\"type\":\"%s\",%s}".formatted(phone, UUID.randomUUID(), type, body));
            TenantContext.runAs(TENANT, () -> inbound.inbound(node, "Asha", PNID));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private void writes(String text) {
        receive("text", "\"text\":{\"body\":\"" + text + "\"}");
    }

    private void taps(String replyId) {
        receive("interactive", "\"interactive\":{\"type\":\"button_reply\",\"button_reply\":{\"id\":\"" + replyId + "\",\"title\":\"x\"}}");
    }

    private void asks(String text) {
        writes(text);
        runJobs();
    }

    /** Runs the queued flow answers, oldest first, as the worker would */
    private int runJobs() {
        List<Map<String, Object>> jobs = jdbc.queryForList("DELETE FROM acmedata.job WHERE job_type = 'ai.flow-reply' RETURNING payload::text AS p, created_at");
        jobs.sort(java.util.Comparator.comparing(j -> (Timestamp) j.get("created_at")));
        jobs.forEach(j -> run(job, (String) j.get("p")));
        return jobs.size();
    }

    private void run(com.kvs.core.messaging.JobHandler handler, String payload) {
        JobContext context = new JobContext() {
            @Override public UUID jobId() { return UUID.randomUUID(); }
            @Override public String tenantId() { return TENANT; }
            @Override public String createdBy() { return null; }
            @Override public int attempt() { return 1; }
            @Override public <T> T payload(Class<T> type) {
                try {
                    return json.readValue(payload, type);
                } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                    throw new IllegalStateException(e);
                }
            }
            @Override public void progress(int done, int total) { }
            @Override public void result(Object result) { }
        };
        TenantContext.runAs(TENANT, () -> {
            try {
                handler.run(context);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static AiRawAnswer raw(String action, String reply, String reason) {
        return new AiRawAnswer(Stop.DONE, "{\"action\":\"%s\",\"reply\":\"%s\",\"reason\":\"%s\",\"language\":\"en\"}".formatted(action, reply, reason),
                new Usage(100, 20, 5, 900));
    }

    private void modelSays(String action, String reply, String reason) {
        doReturn(raw(action, reply, reason)).when(gateway).generate(any(), any());
    }

    private void whileTheModelThinks(String action, Runnable event) {
        doAnswer(i -> {
            event.run();
            return raw(action, "We are open 10 to 7.", "none");
        }).when(gateway).generate(any(), any());
    }

    private List<String> texts() {
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(whatsapp, atLeast(0)).sendText(any(), any(), body.capture());
        return body.getAllValues();
    }

    private String step() {
        return jdbc.queryForObject("SELECT status || ' ' || current_node_key FROM acmedata.flow_run WHERE contact_id = ? ORDER BY started_at DESC LIMIT 1", String.class, contact);
    }

    private String endReason() {
        return jdbc.queryForObject("SELECT status || ' ' || end_reason FROM acmedata.flow_run WHERE contact_id = ?", String.class, contact);
    }

    private List<String> events(String type) {
        return jdbc.queryForList("SELECT payload::text FROM acmedata.flow_run_event WHERE event_type = ? ORDER BY id", String.class, type);
    }

    private List<String> outcomes() {
        return jdbc.queryForList("SELECT outcome FROM acmedata.ai_usage_log WHERE mode = 'FLOW_STEP' ORDER BY id", String.class);
    }

    private boolean hasOwner() {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT assigned_to IS NOT NULL FROM acmedata.deals WHERE id = ?", Boolean.class, deal));
    }

    // ----- answers -----

    @Test
    void eachTextGetsAnAnswerAndTheLastOneMovesOn() {
        start();
        assertThat(step()).isEqualTo("ACTIVE ask_ai");
        assertThat(texts()).isEmpty(); // the step waits

        asks("Timings?");
        assertThat(texts()).singleElement().asString().contains(DISCLOSURE).endsWith("We are open 10 to 7.");
        assertThat(step()).isEqualTo("ACTIVE ask_ai");
        asks("And on Sunday?");
        assertThat(texts().get(1)).isEqualTo("We are open 10 to 7."); // says it is automated once
        assertThat(hasOwner()).isFalse();

        asks("And on Monday?");
        assertThat(texts()).hasSize(4).last().isEqualTo("Goodbye");
        assertThat(endReason()).isEqualTo("ROUTED route");
        assertThat(hasOwner()).isTrue();
        assertThat(events("AI_REPLY")).hasSize(3);
        assertThat(outcomes()).containsExactly("REPLIED", "REPLIED", "REPLIED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.messages WHERE ai_generated", Integer.class)).isEqualTo(3);
    }

    @Test
    void aCustomerWithNoMoreQuestionsGoesOnAtOnce() {
        start();
        modelSays("reply", "Happy to help.", "done");
        asks("No, that is all");
        assertThat(texts()).hasSize(2).last().isEqualTo("Goodbye");
        assertThat(endReason()).isEqualTo("ROUTED route");
    }

    @Test
    void theModelGetsTheStepsInstructionsUnderTheRules() {
        start();
        asks("Timings?");
        ArgumentCaptor<AiPrompt> prompt = ArgumentCaptor.forClass(AiPrompt.class);
        verify(gateway).generate(any(), prompt.capture());
        assertThat(prompt.getValue().dynamicSystem()).contains("Only about timings", "\"done\"");
        assertThat(prompt.getValue().stableSystem()).contains("No medical advice").doesNotContain("Only about timings");
    }

    @Test
    void theFirstMessageIsAnsweredWhenTheFlowBeginsWithTheAgent() {
        // The customer's text opened the lead: nobody has said anything yet
        jdbc.update("INSERT INTO acmedata.messages (tenant_id, conversation_id, sender_type, content_type, content_text, message_id, created_at) "
                + "VALUES (?, ?, 'customer', 'text', 'What are your timings?', 'wamid.first', ?)", TENANT, conversation, at(0));
        start();
        assertThat(runJobs()).isEqualTo(1);
        assertThat(texts()).singleElement().asString().endsWith("We are open 10 to 7.");
    }

    @Test
    void afterAMessageOfTheFlowTheStepWaitsForTheNextText() {
        config("start", "{\"next\":\"hello\"}");
        node("hello", "send_message", "{\"text\":\"Ask me anything\",\"next\":\"ask_ai\"}");
        jdbc.update("INSERT INTO acmedata.messages (tenant_id, conversation_id, sender_type, content_type, content_text, message_id, created_at) "
                + "VALUES (?, ?, 'customer', 'text', 'Hi', 'wamid.first', ?)", TENANT, conversation, at(0));
        start();
        assertThat(runJobs()).isZero();
        assertThat(texts()).containsExactly("Ask me anything");
    }

    @Test
    void theCountStartsAgainWhenTheFlowComesBackToTheStep() {
        config("ask_ai", "{\"maxTurns\":1,\"next\":\"more\"}");
        node("more", "send_buttons", "{\"text\":\"More?\",\"buttons\":[{\"reply_id\":\"yes\",\"title\":{\"en\":\"Yes\"},\"next\":\"ask_ai\"},"
                + "{\"reply_id\":\"no\",\"title\":{\"en\":\"No\"},\"next\":\"bye\"}]}");
        start();
        asks("Timings?");
        assertThat(step()).isEqualTo("ACTIVE more");
        taps("yes");
        assertThat(step()).isEqualTo("ACTIVE ask_ai");
        assertThat(runJobs()).isZero();
        asks("On Sunday?");
        assertThat(step()).isEqualTo("ACTIVE more");
        assertThat(events("AI_REPLY")).hasSize(2);
    }

    // ----- a person is needed -----

    @Test
    void aHandoffFollowsItsOwnLink() {
        start();
        modelSays("handoff", "", "medical");
        asks("Which tablet?");
        assertThat(texts()).containsExactly("A person will write");
        assertThat(events("AI_HANDOFF")).singleElement().asString().contains("medical");
        assertThat(hasOwner()).isTrue();
        assertThat(jdbc.queryForMap("SELECT ai_paused, ai_handoff_reason FROM acmedata.conversations WHERE id = ?", conversation))
                .containsEntry("ai_paused", true).containsEntry("ai_handoff_reason", "medical");
    }

    @Test
    void anEmergencyAlertsThePeopleAndSendsTheHospitalsText() {
        // Nobody is free, so the lead is queued: it must come before the lead that has waited longest
        jdbc.update("UPDATE acmedata.rep_profile SET status = 'OFFLINE'");
        UUID older = lead(jdbc, contact(jdbc, nextPhone(), null), null);
        jdbc.update("INSERT INTO acmedata.lead_routing (deal_id, tenant_id, queued_at) VALUES (?, ?, ?)", older, TENANT, at(-3600));
        start();
        modelSays("emergency", "Take an aspirin", "medical");
        asks("Chest pain");
        assertThat(texts()).hasSize(2).noneMatch(t -> t.contains("aspirin"));
        assertThat(texts().get(0)).contains("112");
        assertThat(texts().get(1)).isEqualTo("A person will write");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.alert WHERE type = 'AI_EMERGENCY' AND deal_id = ?", Integer.class, deal)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT deal_id FROM acmedata.lead_routing WHERE queued_at IS NOT NULL ORDER BY queued_at LIMIT 1", UUID.class)).isEqualTo(deal);
        assertThat(events("AI_HANDOFF")).singleElement().asString().contains("emergency");
    }

    @Test
    void anEmergencyIsNotLostWhenTheTextCanNotBeSent() {
        start();
        modelSays("emergency", "", "medical");
        doThrow(new IllegalStateException("Meta is down")).when(whatsapp).sendText(any(), any(), any());
        asks("Chest pain");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.alert WHERE type = 'AI_EMERGENCY'", Integer.class)).isEqualTo(1);
        assertThat(hasOwner()).isTrue();
    }

    @Test
    void anEmergencyCountsEvenWhenTheCustomerWroteAgain() {
        start();
        whileTheModelThinks("emergency", () -> writes("hello?"));
        asks("Chest pain");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.alert WHERE type = 'AI_EMERGENCY'", Integer.class)).isEqualTo(1);
        assertThat(texts().get(0)).contains("112");
    }

    @Test
    void aFileGoesToAPersonWithoutAModelCall() {
        start();
        receive("image", "\"image\":{\"id\":\"m1\",\"mime_type\":\"image/jpeg\"}");
        assertThat(texts()).containsExactly("A person will write");
        assertThat(events("AI_HANDOFF")).singleElement().asString().contains("file");
        verify(gateway, never()).generate(any(), any());
    }

    @Test
    void anOldButtonAReactionAndStopAreNotQuestions() {
        start();
        taps("lang:en");
        receive("reaction", "\"reaction\":{\"emoji\":\"x\"}");
        writes("STOP");
        assertThat(runJobs()).isZero();
        assertThat(texts()).isEmpty();
        assertThat(step()).isEqualTo("ACTIVE ask_ai");
    }

    // ----- the agent is not available -----

    @Test
    void aProviderFailureGoesOnToAPerson() {
        start();
        doThrow(new AiCallException(AiCallException.Code.TIMEOUT, null)).when(gateway).generate(any(), any());
        asks("Timings?");
        assertThat(texts()).containsExactly("A person will write");
        assertThat(events("AI_HANDOFF")).singleElement().asString().contains("unavailable");
        assertThat(outcomes()).containsExactly("ERROR");
        assertThat(hasOwner()).isTrue();
    }

    @Test
    void anAgentThatIsOffOrOutOfTokensOrPausedGoesOnToAPerson() {
        Runnable[] reasons = {
                () -> org.mockito.Mockito.doCallRealMethod().when(config).requireLive(), // the stored key can't be read
                () -> {
                    doReturn(new AiConfigService.Ready(CONNECTION, "", com.kvs.crm.ai.prompt.AgentTexts.DEFAULTS, true, true, 5, 10)).when(config).requireLive();
                    jdbc.update("INSERT INTO acmedata.ai_usage_log (mode, outcome, provider, model, input_tokens, latency_ms, created_at) "
                            + "VALUES ('DRAFT', 'REPLIED', 'BEDROCK', 'm', 11, 1, ?)", at(0));
                },
                () -> jdbc.update("UPDATE acmedata.conversations SET ai_paused = true, ai_paused_reason = 'MANAGER' WHERE id = ?", conversation)};
        for (Runnable reason : reasons) {
            jdbc.update("DELETE FROM acmedata.flow_run");
            start();
            reason.run();
            asks("Timings?");
            assertThat(endReason()).isEqualTo("ROUTED route");
        }
        assertThat(texts()).hasSize(3).containsOnly("A person will write");
        verify(gateway, never()).generate(any(), any());
    }

    @Test
    void aFullMinuteMakesTheMessageWaitAndAnEmergencyIsStillSeen() {
        start();
        modelSays("emergency", "", "medical");
        for (int i = 0; i < 30; i++) {
            limiter.check("auto-reply:" + TENANT, 30);
        }
        asks("My father has chest pain");
        verify(gateway, never()).generate(any(), any());
        assertThat(texts()).isEmpty();
        assertThat(step()).isEqualTo("ACTIVE ask_ai");
        assertThat(jdbc.queryForList("SELECT payload->>'waits' FROM acmedata.job WHERE job_type = 'ai.flow-reply'", String.class)).containsExactly("1");
        limiter.reset(); // a minute later
        runJobs();
        assertThat(events("AI_HANDOFF")).singleElement().asString().contains("emergency");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.alert WHERE type = 'AI_EMERGENCY'", Integer.class)).isEqualTo(1);
    }

    @Test
    void aMessageThatWaitedTooLongGoesToAPerson() {
        start();
        writes("Timings?");
        for (int i = 0; i < 30; i++) {
            limiter.check("auto-reply:" + TENANT, 30);
        }
        jdbc.update("UPDATE acmedata.job SET payload = jsonb_set(payload, '{waits}', '40') WHERE job_type = 'ai.flow-reply'");
        runJobs();
        assertThat(texts()).containsExactly("A person will write");
        assertThat(events("AI_HANDOFF")).singleElement().asString().contains("unavailable");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.job WHERE job_type = 'ai.flow-reply'", Integer.class)).isZero();
    }

    // ----- what happens while the model thinks -----

    @Test
    void aPersonWhoWritesFirstWins() {
        start();
        whileTheModelThinks("reply", () -> TenantContext.runAs(TENANT, () -> flows.takeOver(conversation, MONDAY_11_IST)));
        asks("Timings?");
        assertThat(texts()).isEmpty();
        assertThat(endReason()).isEqualTo("TAKEN_OVER rep_replied");
        assertThat(outcomes()).containsExactly("STALE");
    }

    @Test
    void aNewerTextIsAnsweredInstead() {
        start();
        writes("Timings?");
        writes("On Sunday?");
        assertThat(runJobs()).isEqualTo(2);
        assertThat(texts()).hasSize(1);
        assertThat(events("AI_REPLY")).singleElement().asString().contains("\"answer\": 1");
    }

    @Test
    void aSilentCustomerTimesOutToAPerson() {
        start();
        asks("Timings?");
        TenantContext.runAs(TENANT, () -> flows.expireStale(MONDAY_11_IST.plusSeconds(9 * 60)));
        assertThat(step()).isEqualTo("ACTIVE ask_ai");
        TenantContext.runAs(TENANT, () -> flows.expireStale(MONDAY_11_IST.plusSeconds(11 * 60)));
        assertThat(endReason()).isEqualTo("TIMED_OUT timeout");
        assertThat(hasOwner()).isTrue();
    }

    @Test
    void anAnswerThatCanNotBeSentGoesToARep() {
        start();
        doThrow(new IllegalStateException("Meta is down")).when(whatsapp).sendText(any(), any(), any());
        asks("Timings?");
        assertThat(endReason()).isEqualTo("FAILED send_failed");
        assertThat(hasOwner()).isTrue();
    }

    @Test
    void theAutomaticReplyDoesNotAnswerTheSameTextAfterTheFlow() {
        jdbc.update("UPDATE acmedata.rep_profile SET status = 'OFFLINE'"); // the lead stays without an owner
        doReturn(true).when(config).autoReplyOn();
        doReturn(java.util.Optional.of(config.requireLive())).when(config).readyToAutoReply();
        config("ask_ai", "{\"maxTurns\":1}");
        start();
        asks("Timings?");
        String payload = jdbc.queryForObject("SELECT payload::text FROM acmedata.job WHERE job_type = 'ai.auto-reply'", String.class);
        run(autoReply, payload);
        assertThat(texts()).hasSize(2).last().isEqualTo("Goodbye");
    }

    @Test
    void theRunKeepsNoWordsOfTheCustomer() {
        start();
        asks("My sugar report secretword");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.flow_run_event WHERE payload::text LIKE '%secretword%'", Integer.class)).isZero();
        verify(whatsapp, never()).sendText(any(), any(), contains("secretword"));
    }

    @Test
    void theLockIsTheOneTheInboundMessageTakes() throws Exception {
        String digits = jdbc.queryForObject("SELECT phone_normalized FROM acmedata.contacts WHERE id = ?", String.class, contact);
        List<String> order = new ArrayList<>();
        CountDownLatch held = new CountDownLatch(1);
        CompletableFuture<Void> first = CompletableFuture.runAsync(() -> TenantContext.runAs(TENANT, () -> tx.executeWithoutResult(s -> {
            SenderLock.take(jdbc, digits);
            held.countDown();
            sleep(400);
            synchronized (order) { order.add("message"); }
        })));
        assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
        TenantContext.runAs(TENANT, () -> tx.executeWithoutResult(s -> {
            SenderLock.take(jdbc, contact);
            synchronized (order) { order.add("answer"); }
        }));
        first.get(5, TimeUnit.SECONDS);
        assertThat(order).containsExactly("message", "answer");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
