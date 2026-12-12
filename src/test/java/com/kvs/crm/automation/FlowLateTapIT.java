package com.kvs.crm.automation;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.automation.service.BotService;
import com.kvs.crm.automation.service.FlowEngine;
import com.kvs.crm.channel.service.WhatsAppClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Bug IF-0001 (bug/IF-0001.md): replays the PROD run of "3a. Hindi Questions" on 12 Dec 2026. The customer taps
 * "एक और प्रश्न" on the "कुछ और?" buttons after the run timed out, and gets no reply.
 *
 * Before the fix the tap was dropped (no send, no event). Now a tap on the menu the run stopped at resumes it, and a tap
 * on another of its menus gets one short reply.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class FlowLateTapIT {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;
    /** The PROD flow's policy (5-minute timeout) */
    static final String POLICY = "{\"onUnknownReply\":\"REPROMPT\",\"maxReprompts\":1,\"timeoutMinutes\":5,\"onExhaust\":\"ROUTE\"}";

    @Autowired FlowEngine flows;
    @Autowired BotService bot;
    @Autowired JdbcTemplate jdbc;
    @MockBean WhatsAppClient whatsapp;

    private UUID contact;
    private UUID conversation;
    private UUID deal;

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".flow");
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_config");
        jdbc.update("INSERT INTO " + SCHEMA + ".whatsapp_config (phone_number_id, waba_id, access_token_enc, is_default, updated_by) "
                + "VALUES ('100000000000009', '200000000000009', 'unused-in-tests', true, (SELECT id FROM common.users WHERE email = 'admin@test'))");
        contact = contact(jdbc, "+919900000557", null);
        conversation = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, last_inbound_at) "
                + "VALUES (?, ?, ?, ?) RETURNING id", UUID.class, TENANT, contact, MAIN_BRANCH, Timestamp.from(NOW));
        deal = lead(jdbc, contact, null);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET conversation_id = ? WHERE id = ?", conversation, deal);
        when(whatsapp.sendButtons(anyString(), anyString(), anyString(), anyList()))
                .thenReturn("wamid.B1", "wamid.B2", "wamid.B3", "wamid.B4", "wamid.B5");
        when(whatsapp.sendText(anyString(), anyString(), anyString()))
                .thenReturn("wamid.T1", "wamid.T2", "wamid.T3", "wamid.T4", "wamid.T5");
        when(whatsapp.sendList(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn("wamid.L1", "wamid.L2", "wamid.L3", "wamid.L4", "wamid.L5");
        questionsFlow();
    }

    @AfterEach
    void tearDown() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".flow");
    }

    /** The shape of PROD's "3a. Hindi Questions": question list → answer → "कुछ और?" (another / talk / no thanks) */
    private void questionsFlow() {
        UUID flow = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key, fallback_policy) "
                + "VALUES (?, 'IF-0001 questions', 'ACTIVE', 'NEW_LEAD', 'start', CAST(? AS jsonb)) RETURNING id", UUID.class, TENANT, POLICY);
        node(flow, "start", "start", "{\"next\":\"ask_question\"}");
        node(flow, "ask_question", "send_list", "{\"source\":\"static\",\"button_label\":\"सवाल चुनें\","
                + "\"text\":\"नीचे दिए गए बटन पर क्लिक करके अपना सवाल चुनें।\",\"rows\":["
                + "{\"reply_id\":\"row_1\",\"title\":\"किन रोगों का इलाज उपलब्ध\",\"next\":\"a_diseases\"},"
                + "{\"reply_id\":\"row_6\",\"title\":\"खुलने का समय\",\"next\":\"a_hours\"}]}");
        node(flow, "a_diseases", "send_message", "{\"text\":\"हमारे डॉक्टर कई प्रकार की बीमारियों का इलाज करते हैं।\",\"next\":\"more\"}");
        node(flow, "a_hours", "send_message", "{\"text\":\"हम खुले हैं।\",\"next\":\"more\"}");
        node(flow, "more", "send_buttons", "{\"text\":\"कुछ और?\",\"buttons\":["
                + "{\"reply_id\":\"btn_1\",\"title\":\"एक और प्रश्न\",\"next\":\"ask_question\"},"
                + "{\"reply_id\":\"btn_2\",\"title\":\"बात करें\",\"next\":\"to_rep\"},"
                + "{\"reply_id\":\"btn_3\",\"title\":\"नहीं, धन्यवाद\",\"next\":\"to_rep\"}]}");
        node(flow, "to_rep", "route", "{}");
    }

    private void node(UUID flow, String key, String type, String config) {
        jdbc.update("INSERT INTO " + SCHEMA + ".flow_node (flow_id, node_key, node_type, config) VALUES (?, ?, ?, CAST(? AS jsonb))",
                flow, key, type, config);
    }

    private void tap(String replyId, Instant at) {
        // The same entry point as WhatsAppInboundProcessor for a reply on an open lead
        TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, replyId, null, at));
    }

    private int sends() {
        return Mockito.mockingDetails(whatsapp).getInvocations().size();
    }

    private int events() {
        return jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".flow_run_event e JOIN " + SCHEMA
                + ".flow_run r ON r.id = e.run_id WHERE r.contact_id = ?", Integer.class, contact);
    }

    private String status() {
        return jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".flow_run WHERE contact_id = ?", String.class, contact);
    }

    @Test
    void aTapWhileTheRunWaitsIsAnswered() {
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));
        tap("row_1", NOW.plusSeconds(10));
        int before = sends();

        tap("btn_1", NOW.plusSeconds(22)); // "एक और प्रश्न" within the timeout

        assertThat(status()).isEqualTo("ACTIVE");
        assertThat(sends()).isGreaterThan(before); // the question list again
    }

    /** The customer's PROD taps up to the timeout. Returns when the run timed out. */
    private Instant replayUntilTimeout() {
        // 19:59:28 start, then the same choices as the customer
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));
        tap("row_1", NOW.plusSeconds(10));                          // किन रोगों का इलाज उपलब्ध
        tap("btn_1", NOW.plusSeconds(22));                          // एक और प्रश्न
        tap("row_6", NOW.plusSeconds(32));                          // खुलने का समय
        tap("btn_1", NOW.plusSeconds(42));                          // एक और प्रश्न
        Instant lastAdvance = NOW.plus(Duration.ofMinutes(4).plusSeconds(31));
        tap("row_6", lastAdvance);                                  // खुलने का समय: the run now waits at "कुछ और?"
        assertThat(status()).isEqualTo("ACTIVE");

        // 5 min 26 s later the tick ends the run and routes the lead (PROD: 20:09:25)
        Instant timedOut = lastAdvance.plus(Duration.ofMinutes(5).plusSeconds(26));
        assertThat(TenantContext.callAs(TENANT, () -> flows.expireStale(timedOut))).isEqualTo(1);
        assertThat(status()).isEqualTo("TIMED_OUT");
        return timedOut;
    }

    private int eventsOf(String type) {
        return jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".flow_run_event e JOIN " + SCHEMA
                + ".flow_run r ON r.id = e.run_id WHERE r.contact_id = ? AND e.event_type = ?", Integer.class, contact, type);
    }

    @Test
    void aTapOnTheMenuAfterTheTimeoutResumesTheRun() {
        Instant timedOut = replayUntilTimeout();
        Mockito.clearInvocations(whatsapp);

        // PROD 20:11: the customer taps "एक और प्रश्न" on the buttons still on their phone
        tap("btn_1", timedOut.plusSeconds(95));

        assertThat(status()).isEqualTo("ACTIVE");
        assertThat(eventsOf("RESUMED")).isEqualTo(1);
        Mockito.verify(whatsapp).sendList(anyString(), anyString(), org.mockito.ArgumentMatchers.eq("नीचे दिए गए बटन पर क्लिक करके अपना सवाल चुनें।"),
                anyString(), anyList());

        // The resumed run goes on as usual: a question, then the menu again
        tap("row_6", timedOut.plusSeconds(105));
        assertThat(status()).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT current_node_key FROM " + SCHEMA + ".flow_run WHERE contact_id = ?", String.class, contact))
                .isEqualTo("more");
    }

    @Test
    void aTapAfterARepWroteIsLeftToTheRep() {
        Instant timedOut = replayUntilTimeout();
        jdbc.update("INSERT INTO " + SCHEMA + ".messages (tenant_id, conversation_id, sender_type, content_text, created_at) "
                + "VALUES (?, ?, 'agent', 'Hello, how can I help?', ?)", TENANT, conversation, Timestamp.from(timedOut.plusSeconds(30)));
        int before = sends();

        tap("btn_1", timedOut.plusSeconds(95));

        assertThat(status()).isEqualTo("TIMED_OUT");
        assertThat(sends()).isEqualTo(before);
    }

    @Test
    void aTapAfterADayIsNotAnswered() {
        Instant timedOut = replayUntilTimeout();
        int before = sends();

        tap("btn_1", timedOut.plus(Duration.ofHours(25)));

        assertThat(status()).isEqualTo("TIMED_OUT");
        assertThat(sends()).isEqualTo(before);
    }

    @Test
    void aTapOnAnOlderMenuGetsOneShortReply() {
        Instant timedOut = replayUntilTimeout();
        Mockito.clearInvocations(whatsapp);

        // "row_1" is on the question list, not on "कुछ और?" where the run stopped: it can't resume
        tap("row_1", timedOut.plusSeconds(60));
        tap("row_1", timedOut.plusSeconds(70));

        assertThat(status()).isEqualTo("TIMED_OUT");
        assertThat(eventsOf("STALE_TAP")).isEqualTo(1);
        Mockito.verify(whatsapp, Mockito.times(1)).sendText(anyString(), anyString(), anyString());
    }

    @Test
    void aTapOnAClosedLeadIsIgnored() {
        Instant timedOut = replayUntilTimeout();
        jdbc.update("UPDATE " + SCHEMA + ".deals SET status = 'won', closed_at = now() WHERE id = ?", deal);
        int before = sends();

        tap("btn_1", timedOut.plusSeconds(95));

        assertThat(status()).isEqualTo("TIMED_OUT");
        assertThat(sends()).isEqualTo(before);
    }
}
