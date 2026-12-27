package com.kvs.crm.sales;

import com.fasterxml.jackson.databind.JsonNode;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.automation.service.FlowEngine;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.MetaGraph;
import com.kvs.crm.channel.service.WhatsAppClient;
import com.kvs.crm.exotel.ExotelPassthruService;
import com.kvs.crm.inbox.service.OutboundMessageService;
import com.kvs.crm.inbox.service.OutboundMessageService.Caller;
import com.kvs.crm.inbox.service.WhatsAppCallService;
import com.kvs.crm.notification.WithFakeExpo;
import com.kvs.crm.sales.service.CallbackTasks;
import com.kvs.crm.sales.service.LeadQueryService;
import com.kvs.crm.sales.service.LeadService;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The call-backs under Tasks: a missed call or an allowed call gives the lead row callbackAt, a reply or an answered call
 * takes it away, and so does Done. Meta is mocked: nothing reaches a phone.
 */
class CallbackTaskIT extends WithFakeExpo {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;
    static final String CUSTOMER = "919900000558";
    static final String PNID = "100000000000558";
    static final UserRef REP = new UserRef(RAVI, "REP");

    @Autowired ExotelPassthruService passthru;
    @Autowired WhatsAppCallService calls;
    @Autowired OutboundMessageService outbound;
    @Autowired FlowEngine flows;
    @Autowired LeadService leadService;
    @Autowired LeadQueryService leads;
    @Autowired CallbackTasks callbacks;
    @Autowired AuthService auth;

    @MockBean WhatsAppClient whatsapp;
    @MockBean MetaGraph meta;
    @MockBean ChannelSettings settings;

    private UUID contact;
    private UUID conversation;
    private UUID deal;

    @BeforeEach
    void setUp() {
        clean();
        tenantNumber(jdbc, PNID, true);
        contact = contact(jdbc, "+" + CUSTOMER, null);
        conversation = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, phone_number_id, last_inbound_at, assigned_agent_id) "
                + "VALUES (?, ?, ?, ?, ?, ?) RETURNING id", UUID.class, TENANT, contact, MAIN_BRANCH, PNID, Timestamp.from(NOW), RAVI);
        deal = lead(jdbc, contact, null);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET conversation_id = ?, assigned_to = ? WHERE id = ?", conversation, RAVI, deal);
        when(settings.accessToken(anyString())).thenReturn("test-token");
        when(whatsapp.sendText(anyString(), anyString(), anyString())).thenReturn("wamid.CB1", "wamid.CB2");
        when(whatsapp.sendCallPermissionRequest(anyString(), anyString(), anyString())).thenReturn("wamid.CB3");
    }

    @AfterEach
    void clean() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".flow");
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_config WHERE phone_number_id = ?", PNID);
        jdbc.update("DELETE FROM common.channel_number WHERE external_id = ?", PNID);
    }

    // ===== Helpers =====

    private Object callbackAt() {
        return TenantContext.callAs(TENANT, () -> leads.detail(REP, deal, NOW)).get("callbackAt");
    }

    private void missedPhoneCall(String sid) {
        TenantContext.runAs(TENANT, () -> passthru.apply(
                Map.of("CallSid", sid, "From", "+" + CUSTOMER, "DialCallStatus", "no-answer", "DialCallDuration", "0"), NOW));
    }

    private void whatsAppCall(String id, String event, String direction) throws Exception {
        JsonNode value = json.readTree("""
                {"calls":[{"id":"%s","from":"%s","event":"%s","direction":"%s","session":{"sdp":"v=0"}}]}"""
                .formatted(id, CUSTOMER, event, direction));
        TenantContext.runAs(TENANT, () -> calls.onWebhook(value.path("calls").path(0), value, PNID));
    }

    private void missedWhatsAppCall(String id) throws Exception {
        whatsAppCall(id, "connect", "USER_INITIATED");
        whatsAppCall(id, "terminate", "USER_INITIATED");
    }

    private void reply() {
        TenantContext.runAs(TENANT, () -> outbound.sendText(conversation, new Caller(RAVI, "REP"), "Sorry we missed you"));
    }

    private void callLead() {
        jdbc.update("UPDATE " + SCHEMA + ".deals SET channel = 'CALL' WHERE id = ?", deal);
    }

    private void node(UUID flow, String key, String type, String config) {
        jdbc.update("INSERT INTO " + SCHEMA + ".flow_node (flow_id, node_key, node_type, config) VALUES (?, ?, ?, CAST(? AS jsonb))",
                flow, key, type, config);
    }

    // ===== What becomes a call-back =====

    @Test
    void aMissedWhatsAppCallOnAWhatsAppLeadIsACallBack() throws Exception {
        assertThat(callbackAt()).isNull();

        missedWhatsAppCall("wacid.CB1");

        assertThat(callbackAt()).isEqualTo(NOW);
        // and so says the list the apps build Tasks from
        var row = TenantContext.callAs(TENANT, () -> leads.list(REP, "mine", null, null, 0, 20, NOW)).items().get(0);
        assertThat(row.get("callbackAt")).isEqualTo(NOW);
    }

    @Test
    void aLaterMissedCallOnAnAnsweredCallLeadIsACallBack() {
        callLead();
        jdbc.update("UPDATE " + SCHEMA + ".deals SET first_response_at = ?, next_follow_up_at = ? WHERE id = ?",
                Timestamp.from(NOW), Timestamp.from(NOW.plusSeconds(86_400)), deal);

        missedPhoneCall("cb-later");

        assertThat(callbackAt()).isEqualTo(NOW);
    }

    @Test
    void anAllowedCallInAFlowIsACallBackAndTheFlowsOwnMessagesLeaveIt() {
        UUID f = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, trigger_config, entry_node_key, fallback_policy) "
                + "VALUES (?, 'call-back test', 'ACTIVE', 'NEW_LEAD', '{}', 'start', '{}') RETURNING id", UUID.class, TENANT);
        node(f, "start", "start", "{\"next\":\"ask\"}");
        node(f, "ask", "ask_call_permission", "{\"text\":\"May we call you?\",\"next\":\"wait\"}");
        node(f, "wait", "wait_call_permission", "{\"accept_next\":\"thanks\",\"reject_next\":\"to_rep\"}");
        node(f, "thanks", "send_message", "{\"text\":\"We will call you soon\",\"next\":\"to_rep\"}");
        node(f, "to_rep", "route", "{}");
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "call_permission:accept", null, NOW));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".messages WHERE conversation_id = ? AND sender_type = 'bot'",
                Integer.class, conversation)).isPositive();
        assertThat(callbackAt()).isEqualTo(NOW);
    }

    @Test
    void aCallLeadWithNoMissedCallRowIsACallBackUntilItHasADateOrAReply() {
        callLead();
        assertThat(callbackAt()).isNotNull();

        jdbc.update("UPDATE " + SCHEMA + ".deals SET next_follow_up_at = ? WHERE id = ?", Timestamp.from(NOW.plusSeconds(3600)), deal);
        assertThat(callbackAt()).isNull();
    }

    // ===== What takes it away =====

    @Test
    void aRepsReplyTakesItAwayAndTheNextMissedCallBringsItBack() throws Exception {
        missedWhatsAppCall("wacid.CB2");

        reply();
        assertThat(callbackAt()).isNull();

        missedWhatsAppCall("wacid.CB3");
        assertThat(callbackAt()).isEqualTo(NOW);
    }

    @Test
    void aPhoneAppReplyTakesAwayOnlyTheCallsMadeBeforeIt() {
        missedPhoneCall("cb-echo");

        TenantContext.runAs(TENANT, () -> leadService.recordFirstResponse(conversation, NOW.minusSeconds(60)));
        assertThat(callbackAt()).isEqualTo(NOW);

        TenantContext.runAs(TENANT, () -> leadService.recordFirstResponse(conversation, NOW));
        assertThat(callbackAt()).isNull();
    }

    @Test
    void anAnsweredPhoneCallTakesItAway() {
        missedPhoneCall("cb-answered-1");

        TenantContext.runAs(TENANT, () -> passthru.apply(
                Map.of("CallSid", "cb-answered-2", "From", "+" + CUSTOMER, "DialCallStatus", "completed", "DialCallDuration", "30"), NOW));

        assertThat(callbackAt()).isNull();
    }

    @Test
    void anAnsweredWhatsAppCallInTakesItAway() throws Exception {
        missedWhatsAppCall("wacid.CB4");

        whatsAppCall("wacid.CB5", "connect", "USER_INITIATED");
        assertThat(callbackAt()).as("still ringing").isEqualTo(NOW);
        TenantContext.callAs(TENANT, () -> calls.answer(REP, "wacid.CB5", "v=0 answer"));

        assertThat(callbackAt()).isNull();
    }

    @Test
    void aWhatsAppCallOutTakesItAwayOnlyWhenTheCustomerAnswers() throws Exception {
        missedWhatsAppCall("wacid.CB6");
        when(meta.startCall(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn("wacid.OUT8", "wacid.OUT9");

        TenantContext.callAs(TENANT, () -> calls.start(REP, deal, "v=0 offer"));
        JsonNode rejected = json.readTree("{\"id\":\"wacid.OUT8\",\"type\":\"call\",\"status\":\"REJECTED\"}");
        TenantContext.runAs(TENANT, () -> calls.onStatus(rejected));
        assertThat(callbackAt()).isEqualTo(NOW);

        TenantContext.callAs(TENANT, () -> calls.start(REP, deal, "v=0 offer"));
        JsonNode accepted = json.readTree("{\"id\":\"wacid.OUT9\",\"type\":\"call\",\"status\":\"ACCEPTED\"}");
        TenantContext.runAs(TENANT, () -> calls.onStatus(accepted));
        assertThat(callbackAt()).isNull();
    }

    // ===== Done and Undo =====

    @Test
    void doneAndUndoOverHttp() {
        missedPhoneCall("cb-done");
        String token = auth.login("ravi@acme.example.test", SEED_PASSWORD).accessToken();
        String path = "/api/v1/leads/" + deal;
        assertThat(call(HttpMethod.GET, path, token, null).getBody().path("callbackAt").asText()).isEqualTo("2026-12-07T05:30:00Z");

        ResponseEntity<JsonNode> done = call(HttpMethod.POST, path + "/callback/done", token, null);
        assertThat(done.getStatusCode().value()).isEqualTo(200);
        assertThat(call(HttpMethod.GET, path, token, null).getBody().path("callbackAt").isNull()).isTrue();
        // Done is not a reply: the lead still waits for its first one
        assertThat(jdbc.queryForObject("SELECT first_response_at FROM " + SCHEMA + ".deals WHERE id = ?", Timestamp.class, deal)).isNull();

        ResponseEntity<JsonNode> undone = call(HttpMethod.POST, path + "/callback/undo", token,
                Map.of("doneAt", done.getBody().path("doneAt").asText()));
        assertThat(undone.getStatusCode().value()).isEqualTo(200);
        assertThat(undone.getBody().path("callbackAt").asText()).isEqualTo("2026-12-07T05:30:00Z");

        assertThat(call(HttpMethod.POST, path + "/callback/undo", token, Map.of()).getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void doneOnACallLeadWithNoMissedCallRowLeavesNothingBehind() {
        callLead();

        Instant doneAt = TenantContext.callAs(TENANT, () -> callbacks.done(REP, deal, NOW));
        assertThat(callbackAt()).isNull();

        TenantContext.runAs(TENANT, () -> callbacks.undo(REP, deal, doneAt));
        assertThat(callbackAt()).isNotNull();
    }

    @Test
    void anotherRepCannotPressDone() {
        missedPhoneCall("cb-other");

        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> callbacks.done(new UserRef(MEENA, "REP"), deal, NOW)))
                .isInstanceOf(ApiException.class);
        assertThat(callbackAt()).isEqualTo(NOW);
    }
}
