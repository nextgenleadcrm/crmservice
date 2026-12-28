package com.kvs.crm.inbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.MetaCallException;
import com.kvs.crm.channel.service.MetaError;
import com.kvs.crm.channel.service.MetaGraph;
import com.kvs.crm.inbox.service.WhatsAppCallService;
import com.kvs.crm.notification.service.LiveEvent;
import com.kvs.crm.notification.service.LiveHub;
import com.kvs.crm.routing.service.RoutingTick;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** WhatsApp voice calls (plan 11, Phase 1) on the real test database. Meta is mocked; the payloads follow Meta's documented shape. */
@SpringBootTest
@RecordApplicationEvents
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class WhatsAppCallIT {

    static final String PNID = "1234567890";
    static final String CALLER = "919900000777";
    static final UserRef REP_RAVI = new UserRef(RAVI, "REP");
    static final UserRef REP_MEENA = new UserRef(MEENA, "REP");

    @Autowired ApplicationEvents events;
    @Autowired WhatsAppCallService calls;
    @Autowired LiveHub hub;
    @Autowired RoutingTick tick;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @MockBean MetaGraph meta;
    @MockBean ChannelSettings settings;
    @MockBean com.kvs.crm.channel.service.ContactMessenger messenger;

    @BeforeEach
    void reset() {
        cleanLeads(jdbc);
        when(settings.accessToken(anyString())).thenReturn("test-token");
    }

    private JsonNode value(String callJson) throws Exception {
        return json.readTree("""
                {"messaging_product":"whatsapp","metadata":{"display_phone_number":"15550000000","phone_number_id":"%s"},
                 "contacts":[{"profile":{"name":"Caller Test"},"wa_id":"%s"}],
                 "calls":[%s]}""".formatted(PNID, CALLER, callJson));
    }

    private void webhook(String callJson) throws Exception {
        JsonNode value = value(callJson);
        TenantContext.runAs(TENANT, () -> calls.onWebhook(value.path("calls").path(0), value, PNID));
    }

    private void connect(String id) throws Exception {
        webhook("""
                {"id":"%s","to":"15550000000","from":"%s","event":"connect","direction":"USER_INITIATED","timestamp":"1801000000",
                 "session":{"sdp_type":"offer","sdp":"v=0 offer"}}""".formatted(id, CALLER));
    }

    private void terminate(String id, String extra) throws Exception {
        webhook("""
                {"id":"%s","to":"15550000000","from":"%s","event":"terminate","direction":"USER_INITIATED","timestamp":"1801000100",
                 "status":"COMPLETED"%s}""".formatted(id, CALLER, extra));
    }

    private String status(String id) {
        return jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".whatsapp_call WHERE id = ?", String.class, id);
    }

    private UUID dealOf(String id) {
        return jdbc.queryForObject("SELECT deal_id FROM " + SCHEMA + ".whatsapp_call WHERE id = ?", UUID.class, id);
    }

    @Test
    void aCallInOpensTheLeadAndRingsWithTheOffer() throws Exception {
        connect("wacid.A1");

        assertThat(status("wacid.A1")).isEqualTo("RINGING");
        UUID deal = dealOf("wacid.A1");
        assertThat(jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal)).isNull();
        assertThat(jdbc.queryForObject("SELECT c.name FROM " + SCHEMA + ".contacts c JOIN " + SCHEMA + ".deals d ON d.contact_id = c.id WHERE d.id = ?",
                String.class, deal)).isEqualTo("Caller Test");
        // every rep is online and the number is open to all, so a rep sees it ringing with the offer
        var ringing = TenantContext.callAs(TENANT, () -> calls.ringing(REP_RAVI));
        assertThat(ringing).hasSize(1);
        assertThat(ringing.get(0).get("sdp")).isEqualTo("v=0 offer");

        connect("wacid.A1"); // a second delivery changes nothing
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".whatsapp_call", Integer.class)).isEqualTo(1);
    }

    /** The mobile app's "keep getting leads" (plan 32, §5.2): ONLINE for leads, but a closed app can't ring for a WhatsApp call */
    @Test
    void anOwnerWhoseAppIsClosedDoesNotKeepTheCallFromTheOthers() throws Exception {
        connect("wacid.A2");
        owns(jdbc, dealOf("wacid.A2"), RAVI);
        terminate("wacid.A2", "");
        jdbc.update("UPDATE " + SCHEMA + ".rep_profile SET available_until = ?, last_seen_at = ? WHERE user_id = ?",
                Timestamp.from(TestClockConfig.MONDAY_11_IST.plusSeconds(3600)), Timestamp.from(TestClockConfig.MONDAY_11_IST.minusSeconds(60)), RAVI);
        events.clear();
        connect("wacid.A3");
        assertThat(rung()).as("the app was open a minute ago").contains(RAVI).doesNotContain(MEENA);
        terminate("wacid.A3", "");

        jdbc.update("UPDATE " + SCHEMA + ".rep_profile SET last_seen_at = ? WHERE user_id = ?",
                Timestamp.from(TestClockConfig.MONDAY_11_IST.minusSeconds(660)), RAVI);
        events.clear();
        connect("wacid.A4");
        assertThat(rung()).contains(RAVI, MEENA);
    }

    /** Plan 35: a call on a number rings the reps who answer it, and only they may take it */
    @Test
    void aCallRingsAndIsAnsweredOnlyByTheRepsOfItsNumber() throws Exception {
        tenantNumber(jdbc, PNID, false);
        try {
            jdbc.update("INSERT INTO " + SCHEMA + ".rep_number (user_id, phone_number_id, tenant_id) VALUES (?, ?, ?)", MEENA, PNID, TENANT);
            events.clear();
            connect("wacid.N1");

            assertThat(rung()).contains(MEENA).doesNotContain(RAVI);
            assertThat(TenantContext.callAs(TENANT, () -> calls.ringing(REP_RAVI))).isEmpty();
            assertThat(TenantContext.callAs(TENANT, () -> calls.ringing(REP_MEENA))).hasSize(1);
            assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> calls.answer(REP_RAVI, "wacid.N1", "v=0 answer")))
                    .isInstanceOf(ApiException.class).extracting("code").isEqualTo("not_your_call");
        } finally {
            jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_config WHERE phone_number_id = ?", PNID);
            jdbc.update("DELETE FROM common.channel_number WHERE external_id = ?", PNID);
        }
    }

    /** The app makes a rep ONLINE, but a WhatsApp call rings only in the web app (plan 32, §8) */
    @Test
    void anOwnerWhoHasOnlyTheMobileAppOpenDoesNotKeepTheCallFromTheOthers() throws Exception {
        connect("wacid.M1");
        owns(jdbc, dealOf("wacid.M1"), RAVI);
        terminate("wacid.M1", "");
        try {
            events.clear();
            connect("wacid.M2");
            assertThat(rung()).as("a rep who uses only the web app, as before").contains(RAVI).doesNotContain(MEENA);
            terminate("wacid.M2", "");

            jdbc.update("INSERT INTO common.mobile_session (user_id, tenant_id, refresh_hash, token_version, platform, expires_at) "
                    + "SELECT id, tenant_id, 'call-test', token_version, 'ANDROID', ? FROM common.users WHERE id = ?",
                    Timestamp.from(TestClockConfig.MONDAY_11_IST.plusSeconds(3600)), RAVI);
            hub.subscribe(TENANT, RAVI, false, false);
            events.clear();
            connect("wacid.M3");
            assertThat(rung()).as("the app is open, the web app is not").contains(RAVI, MEENA);

            hub.subscribe(TENANT, RAVI, false, true);
            events.clear();
            terminate("wacid.M3", "");
            assertThat(heard("call.ended")).as("everybody it rang for hears the end, also when the owner has opened the web app since").contains(RAVI, MEENA);

            events.clear();
            connect("wacid.M4");
            assertThat(rung()).as("the web app is open too").contains(RAVI).doesNotContain(MEENA);
            terminate("wacid.M4", "");
        } finally {
            jdbc.update("DELETE FROM common.mobile_session WHERE refresh_hash = 'call-test'");
        }
    }

    /** The lead waited in the queue past its deadline: answering the call is the first reply, so the timer is over */
    @Test
    void anAnsweredCallIsTheFirstReply() throws Exception {
        connect("wacid.D1");
        UUID lead = dealOf("wacid.D1");
        jdbc.update("INSERT INTO " + SCHEMA + ".lead_routing (deal_id, tenant_id, queued_at, sla_due_at) VALUES (?, ?, ?, ?)", lead, TENANT,
                Timestamp.from(TestClockConfig.MONDAY_11_IST.minusSeconds(360)), Timestamp.from(TestClockConfig.MONDAY_11_IST.minusSeconds(60)));

        TenantContext.runAs(TENANT, () -> calls.answer(REP_MEENA, "wacid.D1", "v=0 answer"));

        assertReplied(lead);
        TenantContext.runAs(TENANT, () -> tick.tickTenant(TestClockConfig.MONDAY_11_IST));
        assertThat(jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, lead)).isEqualTo(MEENA);
    }

    private void assertReplied(UUID lead) {
        assertThat(firstReply(lead)).isEqualTo(TestClockConfig.MONDAY_11_IST);
        assertThat(timer(lead)).isNull();
        assertThat(stage(lead)).isEqualTo("CONTACTED");
    }

    private Instant firstReply(UUID lead) {
        Timestamp at = jdbc.queryForObject("SELECT first_response_at FROM " + SCHEMA + ".deals WHERE id = ?", Timestamp.class, lead);
        return at == null ? null : at.toInstant();
    }

    private Instant timer(UUID lead) {
        Timestamp due = jdbc.queryForObject("SELECT sla_due_at FROM " + SCHEMA + ".lead_routing WHERE deal_id = ?", Timestamp.class, lead);
        return due == null ? null : due.toInstant();
    }

    private String stage(UUID lead) {
        return jdbc.queryForObject("SELECT s.code FROM " + SCHEMA + ".deals d JOIN " + SCHEMA + ".pipeline_stages s ON s.id = d.stage_id "
                + "WHERE d.id = ?", String.class, lead);
    }

    private void startTimer(UUID lead) {
        jdbc.update("INSERT INTO " + SCHEMA + ".lead_routing (deal_id, tenant_id, assigned_at, sla_due_at) VALUES (?, ?, ?, ?)", lead, TENANT,
                Timestamp.from(TestClockConfig.MONDAY_11_IST.minusSeconds(60)), Timestamp.from(TestClockConfig.MONDAY_11_IST.plusSeconds(240)));
    }

    /** Who heard call.incoming since the last clear */
    private List<UUID> rung() {
        return heard("call.incoming");
    }

    private List<UUID> heard(String type) {
        return events.stream(LiveEvent.class).filter(e -> type.equals(e.type())).map(LiveEvent::userId).toList();
    }

    @Test
    void theFirstToAnswerTakesTheCallAndTheLead() throws Exception {
        connect("wacid.B1");

        TenantContext.callAs(TENANT, () -> calls.answer(REP_MEENA, "wacid.B1", "v=0 answer"));

        verify(meta).answerCall(anyString(), eq("test-token"), eq(PNID), eq("wacid.B1"), eq("pre_accept"), eq("v=0 answer"));
        verify(meta).answerCall(anyString(), eq("test-token"), eq(PNID), eq("wacid.B1"), eq("accept"), eq("v=0 answer"));
        assertThat(status("wacid.B1")).isEqualTo("ANSWERED");
        UUID deal = dealOf("wacid.B1");
        assertThat(jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal)).isEqualTo(MEENA);
        assertThat(jdbc.queryForObject("SELECT reason FROM " + SCHEMA + ".assignment WHERE deal_id = ?", String.class, deal)).isEqualTo("CALL_ANSWERED");

        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> calls.answer(REP_RAVI, "wacid.B1", "v=0 answer")))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("call_not_ringing");
    }

    @Test
    void anAnswerWhatsAppRefusesLeavesTheCallRinging() throws Exception {
        connect("wacid.C1");
        doThrow(new MetaCallException(new MetaError("pre_accept", 138000, null, null, "Call is no longer ringing")))
                .when(meta).answerCall(anyString(), anyString(), anyString(), anyString(), eq("pre_accept"), anyString());

        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> calls.answer(REP_RAVI, "wacid.C1", "v=0 answer")))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("call_failed");
        assertThat(status("wacid.C1")).isEqualTo("RINGING");
    }

    @Test
    void anAnsweredCallEndsWithMetasDuration() throws Exception {
        connect("wacid.D1");
        TenantContext.callAs(TENANT, () -> calls.answer(REP_RAVI, "wacid.D1", "v=0 answer"));

        terminate("wacid.D1", ",\"duration\":42");

        assertThat(status("wacid.D1")).isEqualTo("ENDED");
        assertThat(jdbc.queryForObject("SELECT duration_sec FROM " + SCHEMA + ".whatsapp_call WHERE id = 'wacid.D1'", Integer.class)).isEqualTo(42);
    }

    @Test
    void hangingUpTellsMetaAndEndsTheCall() throws Exception {
        connect("wacid.E1");
        TenantContext.callAs(TENANT, () -> calls.answer(REP_RAVI, "wacid.E1", "v=0 answer"));

        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> calls.hangup(REP_MEENA, "wacid.E1")))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("not_your_call");
        TenantContext.runAs(TENANT, () -> calls.hangup(REP_RAVI, "wacid.E1"));

        verify(meta).endCall(anyString(), eq("test-token"), eq(PNID), eq("wacid.E1"), eq("terminate"));
        assertThat(status("wacid.E1")).isEqualTo("ENDED");
    }

    @Test
    void anUnansweredCallIsMissedRoutedAndGetsACallbackTask() throws Exception {
        connect("wacid.F1");

        terminate("wacid.F1", "");

        assertThat(status("wacid.F1")).isEqualTo("MISSED");
        UUID deal = dealOf("wacid.F1");
        assertThat(firstReply(deal)).isNull();
        assertThat(timer(deal)).isNotNull();
        UUID owner = jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal);
        assertThat(owner).isNotNull(); // Monday 11:00 IST, reps in shift: routing picked one
        assertThat(jdbc.queryForObject("SELECT owner_id FROM " + SCHEMA + ".task WHERE deal_id = ? AND type = 'CALLBACK'", UUID.class, deal))
                .isEqualTo(owner);
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> calls.answer(REP_RAVI, "wacid.F1", "v=0 answer")))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("call_not_ringing");
    }

    // ===== Phase 2: calling the customer =====

    /** An open lead of Ravi's with a WhatsApp conversation on our number; the customer last wrote this many hours before the test clock */
    private UUID leadWithConversation(int hoursAgo) {
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID conversation = jdbc.queryForObject(
                "INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, phone_number_id, last_inbound_at) VALUES (?, ?, ?, ?, ?) RETURNING id",
                UUID.class, TENANT, contact, MAIN_BRANCH, PNID, Timestamp.from(TestClockConfig.MONDAY_11_IST.minusSeconds(hoursAgo * 3600L)));
        UUID deal = lead(jdbc, contact, null);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET conversation_id = ?, assigned_to = ? WHERE id = ?", conversation, RAVI, deal);
        return deal;
    }

    private JsonNode callStatus(String id, String state) throws Exception {
        return json.readTree("""
                {"id":"%s","timestamp":"1801000050","type":"call","status":"%s","recipient_id":"919900000777"}""".formatted(id, state));
    }

    @Test
    void thePermissionCheckReadsMetasActions() throws Exception {
        UUID deal = leadWithConversation(2);
        when(meta.callPermission(anyString(), anyString(), anyString(), anyString())).thenReturn(json.readTree("""
                {"permission":{"status":"no_permission"},"actions":[
                  {"action_name":"send_call_permission_request","can_perform_action":true},
                  {"action_name":"start_call","can_perform_action":false}]}"""));

        var p = TenantContext.callAs(TENANT, () -> calls.permission(REP_RAVI, deal));

        assertThat(p).containsEntry("canCall", false).containsEntry("canAsk", true).containsEntry("windowOpen", true)
                .containsEntry("permission", "no_permission");
    }

    @Test
    void askingOutsideThe24HourWindowNeedsTheApprovedConsentTemplate() {
        UUID old = leadWithConversation(30);
        // No approved call_consent_hi yet: refused, and nothing is sent
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> calls.askPermission(REP_RAVI, old)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("consent_template_missing");

        UUID fresh = leadWithConversation(2);
        when(messenger.sendCallPermissionRequest(org.mockito.ArgumentMatchers.any(), anyString())).thenReturn("wamid.ASK1");
        TenantContext.runAs(TENANT, () -> calls.askPermission(REP_RAVI, fresh));
        assertThat(jdbc.queryForObject("SELECT content_text FROM " + SCHEMA + ".messages WHERE message_id = 'wamid.ASK1'", String.class))
                .startsWith("Asked to call");
    }

    @Test
    void outsideTheWindowAHindiCustomerGetsTheApprovedConsentTemplate() {
        // The fixture rows this test adds are removed at the end, whether it passes or not
        boolean configAdded = jdbc.update("INSERT INTO " + SCHEMA + ".whatsapp_config (phone_number_id, waba_id, access_token_enc, updated_by) "
                + "VALUES (?, '1000000000000001', 'x', ?) ON CONFLICT (phone_number_id) DO NOTHING", PNID, RAVI) == 1;
        try {
            String waba = jdbc.queryForObject("SELECT waba_id FROM " + SCHEMA + ".whatsapp_config WHERE phone_number_id = ?", String.class, PNID);
            jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template WHERE name = 'call_consent_hi'");
            jdbc.update("INSERT INTO " + SCHEMA + ".whatsapp_template (tenant_id, waba_id, meta_id, name, language, category, body, status, enabled) "
                    + "VALUES (?, ?, 'meta-consent-hi', 'call_consent_hi', 'hi', 'UTILITY', 'नमस्ते', 'APPROVED', true)", TENANT, waba);
            UUID old = leadWithConversation(30);
            jdbc.update("UPDATE " + SCHEMA + ".contacts SET language = 'hi' WHERE id = (SELECT contact_id FROM " + SCHEMA + ".deals WHERE id = ?)", old);
            when(messenger.sendTemplate(org.mockito.ArgumentMatchers.any(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyList()))
                    .thenReturn("wamid.CONSENT1");

            TenantContext.runAs(TENANT, () -> calls.askPermission(REP_RAVI, old));

            assertThat(jdbc.queryForObject("SELECT template_name FROM " + SCHEMA + ".messages WHERE message_id = 'wamid.CONSENT1'", String.class))
                    .isEqualTo("call_consent_hi");
            // A second ask within 24 hours is refused, and nothing more is sent
            assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> calls.askPermission(REP_RAVI, old)))
                    .isInstanceOf(ApiException.class).extracting("code").isEqualTo("consent_already_sent");
            org.mockito.Mockito.verify(messenger, org.mockito.Mockito.times(1))
                    .sendTemplate(org.mockito.ArgumentMatchers.any(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyList());
        } finally {
            jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template WHERE name = 'call_consent_hi'");
            if (configAdded) {
                jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_config WHERE phone_number_id = ?", PNID);
            }
        }
    }

    @Test
    void anApprovedCallPermissionTemplateIsPreferredOverTheConsentTemplate() throws Exception {
        boolean configAdded = jdbc.update("INSERT INTO " + SCHEMA + ".whatsapp_config (phone_number_id, waba_id, access_token_enc, updated_by) "
                + "VALUES (?, '1000000000000001', 'x', ?) ON CONFLICT (phone_number_id) DO NOTHING", PNID, RAVI) == 1;
        try {
            String waba = jdbc.queryForObject("SELECT waba_id FROM " + SCHEMA + ".whatsapp_config WHERE phone_number_id = ?", String.class, PNID);
            jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template WHERE name IN ('call_consent_hi', 'call_permission_hi')");
            jdbc.update("INSERT INTO " + SCHEMA + ".whatsapp_template (tenant_id, waba_id, meta_id, name, language, category, body, status, enabled) "
                    + "VALUES (?, ?, 'meta-consent-hi', 'call_consent_hi', 'hi', 'UTILITY', 'नमस्ते', 'APPROVED', true)", TENANT, waba);
            jdbc.update("INSERT INTO " + SCHEMA + ".whatsapp_template (tenant_id, waba_id, meta_id, name, language, category, body, status, enabled, call_permission) "
                    + "VALUES (?, ?, 'meta-permission-hi', 'call_permission_hi', 'hi', 'UTILITY', 'क्या हम कॉल कर सकते हैं?', 'APPROVED', false, true)", TENANT, waba);
            UUID old = leadWithConversation(30);
            jdbc.update("UPDATE " + SCHEMA + ".contacts SET language = 'hi' WHERE id = (SELECT contact_id FROM " + SCHEMA + ".deals WHERE id = ?)", old);
            when(meta.callPermission(anyString(), anyString(), anyString(), anyString())).thenReturn(json.readTree("""
                    {"permission":{"status":"no_permission"},"actions":[]}"""));
            when(messenger.sendTemplate(org.mockito.ArgumentMatchers.any(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyList()))
                    .thenReturn("wamid.PERM1");

            var p = TenantContext.callAs(TENANT, () -> calls.permission(REP_RAVI, old));
            assertThat(p).containsEntry("consentKind", "permission").containsEntry("consentReady", true);

            TenantContext.runAs(TENANT, () -> calls.askPermission(REP_RAVI, old));

            assertThat(jdbc.queryForObject("SELECT template_name FROM " + SCHEMA + ".messages WHERE message_id = 'wamid.PERM1'", String.class))
                    .isEqualTo("call_permission_hi");
            assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> calls.askPermission(REP_RAVI, old)))
                    .isInstanceOf(ApiException.class).extracting("code").isEqualTo("consent_already_sent");
        } finally {
            jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template WHERE name IN ('call_consent_hi', 'call_permission_hi')");
            if (configAdded) {
                jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_config WHERE phone_number_id = ?", PNID);
            }
        }
    }

    @Test
    void aCallOutThatIsAnsweredEndsWithoutACallbackTask() throws Exception {
        UUID deal = leadWithConversation(2);
        startTimer(deal);
        when(meta.startCall(anyString(), anyString(), eq(PNID), anyString(), eq("v=0 my offer"))).thenReturn("wacid.OUT1");

        TenantContext.callAs(TENANT, () -> calls.start(REP_RAVI, deal, "v=0 my offer"));
        assertThat(jdbc.queryForObject("SELECT direction || ' ' || status FROM " + SCHEMA + ".whatsapp_call WHERE id = 'wacid.OUT1'", String.class))
                .isEqualTo("BUSINESS_INITIATED RINGING");
        // a call out never rings for the other reps
        assertThat(TenantContext.callAs(TENANT, () -> calls.ringing(REP_MEENA))).isEmpty();

        // ringing is not a reply yet
        assertThat(firstReply(deal)).isNull();

        JsonNode accepted = callStatus("wacid.OUT1", "ACCEPTED");
        TenantContext.runAs(TENANT, () -> calls.onStatus(accepted));
        assertThat(status("wacid.OUT1")).isEqualTo("ANSWERED");
        assertReplied(deal);

        JsonNode value = json.readTree("""
                {"metadata":{"phone_number_id":"%s"},"calls":[{"id":"wacid.OUT1","event":"terminate","direction":"BUSINESS_INITIATED",
                 "status":"COMPLETED","duration":61}]}""".formatted(PNID));
        TenantContext.runAs(TENANT, () -> calls.onWebhook(value.path("calls").path(0), value, PNID));
        assertThat(status("wacid.OUT1")).isEqualTo("ENDED");
        assertThat(jdbc.queryForObject("SELECT duration_sec FROM " + SCHEMA + ".whatsapp_call WHERE id = 'wacid.OUT1'", Integer.class)).isEqualTo(61);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".task WHERE deal_id = ?", Integer.class, deal)).isZero();
    }

    @Test
    void aCallOutTheCustomerDeclinesOrDoesNotAnswer() throws Exception {
        UUID deal = leadWithConversation(2);
        startTimer(deal);
        when(meta.startCall(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn("wacid.OUT2", "wacid.OUT3");

        TenantContext.callAs(TENANT, () -> calls.start(REP_RAVI, deal, "v=0 offer"));
        JsonNode rejected = callStatus("wacid.OUT2", "REJECTED");
        TenantContext.runAs(TENANT, () -> calls.onStatus(rejected));
        assertThat(status("wacid.OUT2")).isEqualTo("DECLINED");

        TenantContext.callAs(TENANT, () -> calls.start(REP_RAVI, deal, "v=0 offer"));
        TenantContext.runAs(TENANT, () -> calls.hangup(REP_RAVI, "wacid.OUT3")); // the rep gives up while it rings
        verify(meta).endCall(anyString(), anyString(), anyString(), eq("wacid.OUT3"), eq("terminate"));
        assertThat(status("wacid.OUT3")).isEqualTo("MISSED");
        // neither a declined call nor one given up on is a reply
        assertThat(firstReply(deal)).isNull();
        assertThat(timer(deal)).isEqualTo(TestClockConfig.MONDAY_11_IST.plusSeconds(240));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".task WHERE deal_id = ?", Integer.class, deal)).isZero();
    }

    @Test
    void noPermissionFromMetaGivesAPlainReason() {
        UUID deal = leadWithConversation(2);
        when(meta.startCall(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new MetaCallException(new MetaError("connect", 138006, null, null, "No approved call permission")));
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> calls.start(REP_RAVI, deal, "v=0 offer")))
                .isInstanceOf(ApiException.class).hasMessageContaining("Ask for permission first");
    }
}
