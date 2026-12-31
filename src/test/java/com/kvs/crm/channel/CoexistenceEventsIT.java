package com.kvs.crm.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.messaging.JobContext;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.channel.job.WhatsAppInboundJob;
import com.kvs.crm.channel.service.WebhookIntake;
import com.kvs.crm.channel.service.WhatsAppAccountUpdates;
import com.kvs.crm.routing.RoutingFixtures;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.kvs.crm.analytic.KpiService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.WhatsAppNumberService;
import com.kvs.crm.inbox.service.WhatsAppCallService;
import com.kvs.crm.web.ApiException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The coexistence webhooks (plan 29, §4) against the real wacrm_test database: intake, then the job, as the worker runs them.
 * The payloads are synthetic, following the shape in plan 29 §4; they are not captured from a real number. Meta is not called.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class CoexistenceEventsIT {

    static final String TENANT = RoutingFixtures.TENANT;
    static final String SCHEMA = "acmedata";
    static final String PNID = "100000000000061";      // coexistence, this tenant
    static final String PLAIN_PNID = "1472233762638906"; // this tenant, not on coexistence (seeded by RoutingFixtures)
    static final String WABA = "200000000000061";
    static final String BUSINESS = "15550000061";
    static final String CUSTOMER = "919900000761";
    static final String OTHER = "919900000762";
    static final String IMPORTED = "919900000763";
    static final String ECHO_TO = "919900000764";
    static final String[] TEST_PHONES = {CUSTOMER, OTHER, IMPORTED, ECHO_TO};

    @Autowired WebhookIntake intake;
    @Autowired WhatsAppInboundJob job;
    @Autowired WhatsAppAccountUpdates accountUpdates;
    @Autowired WhatsAppNumberService numbers;
    @Autowired WhatsAppCallService calls;
    @Autowired KpiService kpis;
    @Autowired com.kvs.crm.automation.service.FlowSettingsService flowSettings;
    @MockBean com.kvs.crm.channel.service.WhatsAppClient whatsapp;
    @Autowired com.kvs.crm.sales.service.LeadQueryService leadQueries;
    @Autowired com.kvs.crm.contact.service.ContactQueryService contactQueries;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        // Meta refuses the bot's question unless a test says otherwise, so a new lead is routed at once
        org.mockito.Mockito.doThrow(new IllegalStateException("no Meta in tests"))
                .when(whatsapp).sendButtons(anyString(), anyString(), anyString(), anyList());
        cleanData();
        RoutingFixtures.cleanLeads(jdbc);
        RoutingFixtures.tenantNumber(jdbc, PLAIN_PNID, true);
        jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id, label) VALUES ('WHATSAPP', ?, ?, 'coexistence test') "
                + "ON CONFLICT DO NOTHING", PNID, TENANT);
        jdbc.update("INSERT INTO " + SCHEMA + ".whatsapp_config (phone_number_id, is_default, waba_id, access_token_enc, updated_by, "
                + "token_source, coexistence, onboarded_at) VALUES (?, false, ?, 'test-token', (SELECT id FROM common.users WHERE email = 'admin@test'), 'EMBEDDED', true, now())", PNID, WABA);
    }

    @AfterEach
    void tearDown() {
        // Other suites delete contacts; this suite's history rows point at them, so they are removed here too
        cleanData();
    }

    /** Only the rows this suite creates: its numbers, its contacts and what they hold. */
    private void cleanData() {
        jdbc.execute("DELETE FROM " + SCHEMA + ".webhook_event");
        jdbc.execute("DELETE FROM " + SCHEMA + ".job");
        jdbc.update("DELETE FROM " + SCHEMA + ".wa_history_message WHERE phone_number_id = ? OR contact_id IN (SELECT id FROM "
                + SCHEMA + ".contacts WHERE phone_normalized = ANY(?))", PNID, (Object) TEST_PHONES);
        jdbc.update("DELETE FROM " + SCHEMA + ".phone_sync WHERE phone_number_id = ?", PNID);
        RoutingFixtures.cleanLeads(jdbc); // deals and flow runs point at the contacts deleted below; history is gone by now
        jdbc.update("DELETE FROM " + SCHEMA + ".messages WHERE message_id LIKE 'wamid.CX%'");
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_config SET answers_first = 'LEAD_DESK' WHERE phone_number_id = ?", PNID);
        jdbc.update("DELETE FROM " + SCHEMA + ".conversations WHERE contact_id IN (SELECT id FROM " + SCHEMA
                + ".contacts WHERE phone_normalized = ANY(?))", (Object) TEST_PHONES);
        jdbc.update("DELETE FROM " + SCHEMA + ".contacts WHERE phone_normalized = ANY(?)", (Object) TEST_PHONES);
        jdbc.update("DELETE FROM " + SCHEMA + ".alert WHERE message LIKE 'WhatsApp disconnected%'");
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_config WHERE phone_number_id = ?", PNID);
        jdbc.update("DELETE FROM common.channel_number WHERE provider = 'WHATSAPP' AND external_id = ?", PNID);
        jdbc.update("DELETE FROM " + SCHEMA + ".flow_settings");
        jdbc.update("DELETE FROM " + SCHEMA + ".flow");
    }

    // ---- history --------------------------------------------------------------------------------------------------------

    @Test
    void historyChunksAreStoredOnceAndProgressNeverGoesBack() throws Exception {
        runEvent(history(100,
                "{\"id\":\"wamid.CX-H1\",\"from\":\"" + CUSTOMER + "\",\"timestamp\":\"1801000000\",\"type\":\"text\",\"text\":{\"body\":\"hi\"}}",
                "{\"id\":\"wamid.CX-H2\",\"from\":\"" + BUSINESS + "\",\"timestamp\":\"1801000010\",\"type\":\"text\",\"text\":{\"body\":\"hello\"}}"));
        // A late chunk with a smaller progress, repeating H1
        runEvent(history(40,
                "{\"id\":\"wamid.CX-H1\",\"from\":\"" + CUSTOMER + "\",\"timestamp\":\"1801000000\",\"type\":\"text\",\"text\":{\"body\":\"hi\"}}"));

        assertThat(count("SELECT count(*) FROM acmedata.wa_history_message WHERE phone_number_id = ?", PNID)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT direction FROM acmedata.wa_history_message WHERE message_id = 'wamid.CX-H2'", String.class))
                .isEqualTo("out");
        assertThat(jdbc.queryForObject("SELECT direction FROM acmedata.wa_history_message WHERE message_id = 'wamid.CX-H1'", String.class))
                .isEqualTo("in");
        assertThat(jdbc.queryForObject("SELECT state FROM acmedata.phone_sync WHERE phone_number_id = ? AND kind = 'HISTORY'", String.class, PNID))
                .isEqualTo("DONE");
        assertThat(jdbc.queryForObject("SELECT progress FROM acmedata.phone_sync WHERE phone_number_id = ? AND kind = 'HISTORY'", Integer.class, PNID))
                .isEqualTo(100);
    }

    @Test
    void historyStoresNoLeadNoConversationAndNoWindow() throws Exception {
        runEvent(history(100,
                "{\"id\":\"wamid.CX-H3\",\"from\":\"" + CUSTOMER + "\",\"timestamp\":\"1801000000\",\"type\":\"text\",\"text\":{\"body\":\"old\"}}"));

        assertThat(count("SELECT count(*) FROM acmedata.deals")).isZero();
        assertThat(count("SELECT count(*) FROM acmedata.conversations c JOIN acmedata.contacts k ON k.id = c.contact_id WHERE k.phone_normalized = ?", CUSTOMER))
                .isZero();
    }

    @Test
    void aDeclinedHistorySyncIsMarkedDeclined() throws Exception {
        runEvent("{\"object\":\"whatsapp_business_account\",\"entry\":[{\"id\":\"" + WABA + "\",\"changes\":[{\"field\":\"history\",\"value\":{"
                + "\"metadata\":{\"display_phone_number\":\"" + BUSINESS + "\",\"phone_number_id\":\"" + PNID + "\"},"
                + "\"history\":[{\"errors\":[{\"code\":2593109,\"title\":\"declined\"}]}]}}]}]}");

        assertThat(jdbc.queryForObject("SELECT state FROM acmedata.phone_sync WHERE phone_number_id = ? AND kind = 'HISTORY'", String.class, PNID))
                .isEqualTo("DECLINED");
    }

    // ---- contacts ---------------------------------------------------------------------------------------------------------

    @Test
    void phoneContactsAreImportedWithoutConsentAndNotDuplicated() throws Exception {
        // An existing contact that already consented keeps its consent
        jdbc.update("INSERT INTO " + SCHEMA + ".contacts (tenant_id, phone, name, consent_at, created_at, updated_at) "
                + "VALUES (?, ?, 'Known', now(), now(), now())", TENANT, "+" + OTHER);

        runEvent(stateSync("+" + IMPORTED, "Imported Person"), stateSync("+" + OTHER, "Renamed"));
        runEvent(stateSync("+" + IMPORTED, "Imported Person"));

        assertThat(count("SELECT count(*) FROM acmedata.contacts WHERE phone_normalized = ?", IMPORTED)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT consent_at IS NULL FROM acmedata.contacts WHERE phone_normalized = ?", Boolean.class, IMPORTED))
                .as("an imported contact is not messageable by broadcast").isTrue();
        assertThat(jdbc.queryForObject("SELECT consent_at IS NULL FROM acmedata.contacts WHERE phone_normalized = ?", Boolean.class, OTHER))
                .as("an existing contact keeps its consent").isFalse();
        assertThat(jdbc.queryForObject("SELECT name FROM acmedata.contacts WHERE phone_normalized = ?", String.class, OTHER))
                .as("an existing name is kept").isEqualTo("Known");
        assertThat(jdbc.queryForObject("SELECT state FROM acmedata.phone_sync WHERE phone_number_id = ? AND kind = 'CONTACTS'", String.class, PNID))
                .isEqualTo("RECEIVING");
    }

    // ---- echoes ------------------------------------------------------------------------------------------------------------

    @Test
    void anEchoIsStoredOnceAsAPhoneReplyAndNeverMovesTheLastInboundTime() throws Exception {
        UUID conversation = openConversation(ECHO_TO, "2026-12-14T09:00:00Z");

        runEvent(echo("wamid.CX-E1", ECHO_TO, "Sent from the app", 1801000100L));
        runEvent(echo("wamid.CX-E1", ECHO_TO, "Sent from the app", 1801000100L));

        assertThat(count("SELECT count(*) FROM acmedata.messages WHERE message_id = 'wamid.CX-E1'")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT sender_type FROM acmedata.messages WHERE message_id = 'wamid.CX-E1'", String.class))
                .isEqualTo("phone_app");
        assertThat(jdbc.queryForObject("SELECT last_inbound_at FROM acmedata.conversations WHERE id = ?", java.sql.Timestamp.class, conversation).toInstant())
                .as("the customer's last inbound time is unchanged").isEqualTo(java.time.Instant.parse("2026-12-14T09:00:00Z"));
        assertThat(jdbc.queryForObject("SELECT last_reply_at FROM acmedata.conversations WHERE id = ?", java.sql.Timestamp.class, conversation))
                .as("the reply time is set").isNotNull();
        assertThat(count("SELECT count(*) FROM acmedata.deals")).isZero();
    }

    @Test
    void aMessageTheSystemSentThroughTheApiIsNotCountedAsAPhoneReply() throws Exception {
        UUID conversation = openConversation(ECHO_TO, "2026-12-14T09:00:00Z");
        jdbc.update("INSERT INTO " + SCHEMA + ".messages (tenant_id, conversation_id, phone_number_id, sender_type, content_type, "
                + "content_text, message_id, status, created_at) VALUES (?, ?, ?, 'agent', 'text', 'api send', 'wamid.CX-API1', 'sent', now())",
                TENANT, conversation, PNID);

        runEvent(echo("wamid.CX-API1", ECHO_TO, "api send", 1801000200L));

        assertThat(count("SELECT count(*) FROM acmedata.messages WHERE message_id = 'wamid.CX-API1' AND sender_type = 'phone_app'")).isZero();
        assertThat(jdbc.queryForObject("SELECT last_reply_at FROM acmedata.conversations WHERE id = ?", java.sql.Timestamp.class, conversation))
                .as("nothing new").isNull();
    }

    @Test
    void anEchoToAContactWithNoConversationIsKeptAsHistoryOnly() throws Exception {
        runEvent(echo("wamid.CX-E2", ECHO_TO, "earlier", 1801000300L));

        assertThat(count("SELECT count(*) FROM acmedata.wa_history_message WHERE message_id = 'wamid.CX-E2' AND direction = 'out'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM acmedata.conversations c JOIN acmedata.contacts k ON k.id = c.contact_id WHERE k.phone_normalized = ?", ECHO_TO))
                .isZero();
        assertThat(count("SELECT count(*) FROM acmedata.deals")).isZero();
    }

    // ---- scope ----------------------------------------------------------------------------------------------------------------

    @Test
    void aNumberNotOnCoexistenceIsIgnored() throws Exception {
        String body = "{\"object\":\"whatsapp_business_account\",\"entry\":[{\"id\":\"" + WABA + "\",\"changes\":[{\"field\":\"history\",\"value\":{"
                + "\"metadata\":{\"display_phone_number\":\"" + BUSINESS + "\",\"phone_number_id\":\"" + PLAIN_PNID + "\"},"
                + "\"history\":[{\"metadata\":{\"progress\":100},\"threads\":[{\"id\":\"" + CUSTOMER + "\",\"messages\":["
                + "{\"id\":\"wamid.CX-PLAIN\",\"from\":\"" + CUSTOMER + "\",\"timestamp\":\"1801000000\",\"type\":\"text\",\"text\":{\"body\":\"x\"}}]}]}]}}]}]}";
        runEvent(body);

        assertThat(count("SELECT count(*) FROM acmedata.wa_history_message WHERE message_id = 'wamid.CX-PLAIN'")).isZero();
    }

    // ---- account updates ----------------------------------------------------------------------------------------------------

    @Test
    void removalKeepsMetaReasonAlertsAndReconnectClearsIt() throws Exception {
        var removed = json.readTree("{\"event\":\"PARTNER_REMOVED\",\"waba_info\":{\"waba_id\":\"" + WABA + "\"},"
                + "\"disconnection_info\":{\"reason\":\"GRANT_REVOKED\"}}");
        TenantContext.runAs(TENANT, () -> accountUpdates.apply(TENANT, removed, WABA));

        assertThat(jdbc.queryForObject("SELECT disconnect_reason FROM acmedata.whatsapp_config WHERE phone_number_id = ?", String.class, PNID))
                .isEqualTo("partner_removed: GRANT_REVOKED");
        assertThat(count("SELECT count(*) FROM acmedata.alert WHERE message LIKE '%GRANT_REVOKED%'")).isEqualTo(1);

        var reconnected = json.readTree("{\"event\":\"ACCOUNT_RECONNECTED\",\"waba_info\":{\"waba_id\":\"" + WABA + "\"}}");
        TenantContext.runAs(TENANT, () -> accountUpdates.apply(TENANT, reconnected, WABA));

        assertThat(jdbc.queryForObject("SELECT disconnected_at IS NULL FROM acmedata.whatsapp_config WHERE phone_number_id = ?", Boolean.class, PNID))
                .isTrue();
    }

    // ---- answers first (plan 29, §5) and the phone reply ---------------------------------------------------------------

    @Test
    void aPhoneReplyIsAFirstReplyThatStopsTheSlaAndCountsInKpisSeparately() throws Exception {
        runEvent(inbound(CUSTOMER, "wamid.CX-IN1", "Hello, I need an appointment"));
        assertThat(count("SELECT count(*) FROM acmedata.deals d JOIN acmedata.contacts c ON c.id = d.contact_id WHERE c.phone_normalized = ?", CUSTOMER))
                .as("the inbound message opened a lead").isEqualTo(1);

        runEvent(echo("wamid.CX-E9", CUSTOMER, "Sent from the app", 1801000400L));

        assertThat(jdbc.queryForObject("SELECT first_response_at IS NOT NULL FROM acmedata.deals d JOIN acmedata.contacts c ON c.id = d.contact_id "
                + "WHERE c.phone_normalized = ?", Boolean.class, CUSTOMER)).as("the phone reply is the first reply").isTrue();
        assertThat(jdbc.queryForObject("SELECT sla_due_at IS NULL FROM acmedata.lead_routing lr JOIN acmedata.deals d ON d.id = lr.deal_id "
                + "JOIN acmedata.contacts c ON c.id = d.contact_id WHERE c.phone_normalized = ?", Boolean.class, CUSTOMER))
                .as("the SLA clock stops").isTrue();
        var kpi = TenantContext.callAs(TENANT, () -> kpis.kpis(admin(), java.time.Instant.parse("2026-12-01T00:00:00Z"),
                java.time.Instant.parse("2027-01-31T00:00:00Z")));
        assertThat(kpi.get("repliedFromPhoneApp")).isEqualTo(1L);
    }

    @Test
    void anAutomaticMessageFromThePhoneLeavesTheFlowAndTheSlaRunning() throws Exception {
        useLeadIntakeFlow();
        runEvent(inbound(CUSTOMER, "wamid.CX-IN4", "Hello"));
        assertThat(flowRuns(CUSTOMER, "ACTIVE")).as("the new-lead flow is waiting").isEqualTo(1);
        long wrote = customerWroteAt("wamid.CX-IN4");

        // The greeting, a moment after the customer's message; and one stamped just before it was processed here
        runEvent(echo("wamid.CX-AUTO1", CUSTOMER, "Thank you for contacting us", wrote + 2),
                echo("wamid.CX-AUTO2", CUSTOMER, "We are away", wrote - 2));

        assertThat(count("SELECT count(*) FROM acmedata.messages WHERE message_id LIKE 'wamid.CX-AUTO%' AND sender_type = 'phone_app'"))
                .as("still shown in the thread").isEqualTo(2);
        assertThat(flowRuns(CUSTOMER, "ACTIVE")).isEqualTo(1);
        assertThat(lead(CUSTOMER, "d.first_response_at IS NULL")).as("nobody has replied").isTrue();
    }

    @Test
    void aReplyTypedOnThePhoneEndsTheFlowAndTheLeadIsRouted() throws Exception {
        useLeadIntakeFlow();
        runEvent(inbound(CUSTOMER, "wamid.CX-IN5", "Hello"));
        assertThat(flowRuns(CUSTOMER, "ACTIVE")).isEqualTo(1);

        runEvent(echo("wamid.CX-HUMAN", CUSTOMER, "Which day suits you?", customerWroteAt("wamid.CX-IN5") + 60));

        assertThat(flowRuns(CUSTOMER, "TAKEN_OVER")).isEqualTo(1);
        assertThat(lead(CUSTOMER, "d.first_response_at IS NOT NULL")).isTrue();
        assertThat(lead(CUSTOMER, "d.assigned_to IS NOT NULL OR EXISTS (SELECT 1 FROM acmedata.lead_routing lr "
                + "WHERE lr.deal_id = d.id AND lr.queued_at IS NOT NULL)")).as("somebody gets the lead, or it waits in the queue").isTrue();
    }

    @Test
    void aNumberThatAnswersFirstOnThePhoneSendsNoBotOrFlowMessage() throws Exception {
        jdbc.update("UPDATE acmedata.whatsapp_config SET answers_first = 'PHONE_APP' WHERE phone_number_id = ?", PNID);

        runEvent(inbound(OTHER, "wamid.CX-IN2", "Hi"));

        assertThat(count("SELECT count(*) FROM acmedata.deals d JOIN acmedata.contacts c ON c.id = d.contact_id WHERE c.phone_normalized = ?", OTHER))
                .as("Lead Desk still makes the lead").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM acmedata.flow_run r JOIN acmedata.contacts c ON c.id = r.contact_id WHERE c.phone_normalized = ?", OTHER))
                .as("no flow starts").isZero();
        assertThat(count("SELECT count(*) FROM acmedata.messages m JOIN acmedata.conversations v ON v.id = m.conversation_id "
                + "JOIN acmedata.contacts c ON c.id = v.contact_id WHERE c.phone_normalized = ? AND m.sender_type IN ('bot','agent')", OTHER))
                .as("no bot or rep message is sent").isZero();
    }

    @Test
    void onlyACoexistenceNumberCanAnswerOnThePhone() {
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> { numbers.setAnswersFirst(admin(), PLAIN_PNID, "PHONE_APP"); return null; }))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("not_coexistence"));
        TenantContext.runAs(TENANT, () -> numbers.setAnswersFirst(admin(), PNID, "PHONE_APP"));
        assertThat(jdbc.queryForObject("SELECT answers_first FROM acmedata.whatsapp_config WHERE phone_number_id = ?", String.class, PNID))
                .isEqualTo("PHONE_APP");
    }

    @Test
    void callsAreRefusedOnACoexistenceNumber() throws Exception {
        runEvent(inbound(OTHER, "wamid.CX-IN3", "Call me"));
        UUID deal = jdbc.queryForObject("SELECT d.id FROM acmedata.deals d JOIN acmedata.contacts c ON c.id = d.contact_id "
                + "WHERE c.phone_normalized = ?", UUID.class, OTHER);

        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> calls.start(admin(), deal, "v=0\r\n")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("calling_unavailable_coexistence"));
    }

    @Test
    void aLeadOnACoexistenceNumberSaysSoSoTheWebAppHidesCloudCalls() throws Exception {
        runEvent(inbound(OTHER, "wamid.CX-IN4", "Hello"));
        UUID deal = jdbc.queryForObject("SELECT d.id FROM acmedata.deals d JOIN acmedata.contacts c ON c.id = d.contact_id "
                + "WHERE c.phone_normalized = ?", UUID.class, OTHER);

        var lead = TenantContext.callAs(TENANT, () -> leadQueries.detail(admin(), deal, java.time.Instant.parse("2026-12-15T10:00:00Z")));

        assertThat(lead.get("replyNumberCoexistence")).isEqualTo(true);
    }

    @Test
    void phoneHistoryIsReadOnlyPagedNewestFirstAndHidesTheTextOfDeletedMessages() throws Exception {
        runEvent(inbound(OTHER, "wamid.CX-IN5", "Hello"));
        UUID deal = jdbc.queryForObject("SELECT d.id FROM acmedata.deals d JOIN acmedata.contacts c ON c.id = d.contact_id "
                + "WHERE c.phone_normalized = ?", UUID.class, OTHER);
        UUID contact = jdbc.queryForObject("SELECT contact_id FROM acmedata.deals WHERE id = ?", UUID.class, deal);
        for (int i = 1; i <= 3; i++) {
            jdbc.update("INSERT INTO acmedata.wa_history_message (contact_id, phone_number_id, message_id, direction, sent_at, content_text, deleted_at) "
                    + "VALUES (?, ?, ?, 'out', ?, ?, ?)", contact, PNID, "wamid.CX-H" + i,
                    java.sql.Timestamp.from(java.time.Instant.parse("2026-12-0" + i + "T10:00:00Z")), "old " + i,
                    i == 2 ? java.sql.Timestamp.from(java.time.Instant.parse("2026-12-12T00:00:00Z")) : null);
        }
        java.time.Instant now = java.time.Instant.parse("2026-12-15T10:00:00Z");

        var first = TenantContext.callAs(TENANT, () -> leadQueries.phoneHistory(admin(), deal, null, 2));
        assertThat(first.count()).as("every imported row counts, the lead's own message does not").isEqualTo(3);
        assertThat(first.items()).hasSize(2);
        assertThat(first.items().get(0).get("contentText")).isEqualTo("old 3");
        assertThat(first.items().get(1).get("contentText")).as("the deleted message keeps its place, not its text").isNull();

        var older = TenantContext.callAs(TENANT, () -> leadQueries.phoneHistory(admin(), deal,
                (java.time.Instant) first.items().get(1).get("sentAt"), 2));
        assertThat(older.items()).hasSize(1);
        assertThat(older.items().get(0).get("contentText")).isEqualTo("old 1");
    }

    @Test
    void aRepSeesPhoneHistoryOnlyForTheirOwnLead() throws Exception {
        runEvent(inbound(OTHER, "wamid.CX-IN6", "Hello"));
        UUID deal = jdbc.queryForObject("SELECT d.id FROM acmedata.deals d JOIN acmedata.contacts c ON c.id = d.contact_id "
                + "WHERE c.phone_normalized = ?", UUID.class, OTHER);
        jdbc.update("UPDATE acmedata.deals SET assigned_to = ? WHERE id = ?", com.kvs.crm.routing.RoutingFixtures.RAVI, deal);

        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> leadQueries.phoneHistory(
                new UserRef(com.kvs.crm.routing.RoutingFixtures.MEENA, "REP"), deal, null, 50)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("not_found"));
        var own = TenantContext.callAs(TENANT, () -> leadQueries.phoneHistory(
                new UserRef(com.kvs.crm.routing.RoutingFixtures.RAVI, "REP"), deal, null, 50));
        assertThat(own.count()).isZero();
    }

    @Test
    void aContactFromThePhoneAddressBookIsMarkedAndItsHistoryShowsOnTheContact() throws Exception {
        runEvent(stateSync("+" + IMPORTED, "Imported Person"));
        UUID contact = jdbc.queryForObject("SELECT id FROM acmedata.contacts WHERE phone = ?", UUID.class, "+" + IMPORTED);
        assertThat(jdbc.queryForObject("SELECT origin FROM acmedata.contacts WHERE id = ?", String.class, contact))
                .isEqualTo("PHONE_CONTACTS");
        jdbc.update("INSERT INTO acmedata.wa_history_message (contact_id, phone_number_id, message_id, direction, sent_at, content_text) "
                + "VALUES (?, ?, ?, 'in', ?, ?)", contact, PNID, "wamid.CX-CH1",
                java.sql.Timestamp.from(java.time.Instant.parse("2026-12-04T10:00:00Z")), "Hi from the phone");

        var page = TenantContext.callAs(TENANT, () -> contactQueries.phoneHistory(admin(), contact, null, 50));
        assertThat(page.count()).isEqualTo(1);
        assertThat(page.items().get(0).get("contentText")).isEqualTo("Hi from the phone");
    }

    private UserRef admin() {
        return new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'admin@test'", UUID.class), "ADMIN");
    }

    /** When the customer's message was processed here, in Meta's epoch seconds: the echo's clock is counted from it */
    private long customerWroteAt(String messageId) {
        return jdbc.queryForObject("SELECT floor(extract(epoch FROM created_at))::bigint FROM acmedata.messages WHERE message_id = ?",
                Long.class, messageId);
    }

    /** New leads are asked by the "Lead intake" flow, whose first question the mocked Meta accepts */
    private void useLeadIntakeFlow() {
        jdbc.update("INSERT INTO " + SCHEMA + ".flow_settings (tenant_id, engine) VALUES (?, 'FLOW')", TENANT);
        TenantContext.runAs(TENANT, () -> flowSettings.ensureLeadIntake(null, TestClockConfig.MONDAY_11_IST));
        org.mockito.Mockito.doReturn("wamid.CX-ASK").when(whatsapp).sendButtons(anyString(), anyString(), anyString(), anyList());
    }

    private long flowRuns(String phone, String status) {
        return count("SELECT count(*) FROM acmedata.flow_run r JOIN acmedata.contacts c ON c.id = r.contact_id "
                + "WHERE c.phone_normalized = ? AND r.status = ?", phone, status);
    }

    private Boolean lead(String phone, String condition) {
        return jdbc.queryForObject("SELECT " + condition + " FROM acmedata.deals d JOIN acmedata.contacts c ON c.id = d.contact_id "
                + "WHERE c.phone_normalized = ?", Boolean.class, phone);
    }

    private static String inbound(String from, String id, String text) {
        return "{\"object\":\"whatsapp_business_account\",\"entry\":[{\"id\":\"" + WABA + "\",\"changes\":[{\"field\":\"messages\",\"value\":{"
                + "\"messaging_product\":\"whatsapp\","
                + "\"metadata\":{\"display_phone_number\":\"" + BUSINESS + "\",\"phone_number_id\":\"" + PNID + "\"},"
                + "\"contacts\":[{\"profile\":{\"name\":\"Customer\"},\"wa_id\":\"" + from + "\"}],"
                + "\"messages\":[{\"from\":\"" + from + "\",\"id\":\"" + id + "\",\"timestamp\":\"1801000350\",\"type\":\"text\",\"text\":{\"body\":\"" + text + "\"}}]"
                + "}}]}]}";
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------------

    private static String history(int progress, String... messages) {
        return "{\"object\":\"whatsapp_business_account\",\"entry\":[{\"id\":\"" + WABA + "\",\"changes\":[{\"field\":\"history\",\"value\":{"
                + "\"metadata\":{\"display_phone_number\":\"" + BUSINESS + "\",\"phone_number_id\":\"" + PNID + "\"},"
                + "\"history\":[{\"metadata\":{\"phase\":0,\"chunk_order\":0,\"progress\":" + progress + "},"
                + "\"threads\":[{\"id\":\"" + CUSTOMER + "\",\"messages\":[" + String.join(",", messages) + "]}]}]}}]}]}";
    }

    private static String stateSync(String phone, String fullName) {
        return "{\"object\":\"whatsapp_business_account\",\"entry\":[{\"id\":\"" + WABA + "\",\"changes\":[{\"field\":\"smb_app_state_sync\",\"value\":{"
                + "\"metadata\":{\"display_phone_number\":\"" + BUSINESS + "\",\"phone_number_id\":\"" + PNID + "\"},"
                + "\"state_sync\":[{\"type\":\"contact\",\"action\":\"add\",\"contact\":{\"full_name\":\"" + fullName
                + "\",\"phone_number\":\"" + phone + "\"}}]}}]}]}";
    }

    private static String echo(String id, String to, String body, long timestamp) {
        return "{\"object\":\"whatsapp_business_account\",\"entry\":[{\"id\":\"" + WABA + "\",\"changes\":[{\"field\":\"smb_message_echoes\",\"value\":{"
                + "\"metadata\":{\"display_phone_number\":\"" + BUSINESS + "\",\"phone_number_id\":\"" + PNID + "\"},"
                + "\"message_echoes\":[{\"from\":\"" + BUSINESS + "\",\"to\":\"" + to + "\",\"id\":\"" + id + "\",\"timestamp\":\"" + timestamp
                + "\",\"type\":\"text\",\"text\":{\"body\":\"" + body + "\"}}]}}]}]}";
    }

    private UUID openConversation(String phone, String lastInboundIso) {
        jdbc.update("INSERT INTO " + SCHEMA + ".contacts (tenant_id, phone, name, consent_at, created_at, updated_at) "
                + "VALUES (?, ?, NULL, now(), now(), now()) ON CONFLICT DO NOTHING", TENANT, "+" + phone);
        UUID contact = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".contacts WHERE phone_normalized = ?", UUID.class, phone);
        UUID branch = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".branch ORDER BY created_at LIMIT 1", UUID.class);
        return jdbc.queryForObject("INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, last_inbound_at, first_inbound_at) "
                + "VALUES (?, ?, ?, CAST(? AS timestamptz), CAST(? AS timestamptz)) RETURNING id", UUID.class,
                TENANT, contact, branch, lastInboundIso, lastInboundIso);
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private void runEvent(String... bodies) throws Exception {
        for (String body : bodies) {
            UUID eventId = TenantContext.callAs(TENANT, () -> intake.store("WHATSAPP",
                    body.getBytes(StandardCharsets.UTF_8), WhatsAppInboundJob.TYPE));
            TenantContext.runAs(TENANT, () -> {
                try {
                    job.run(context(eventId));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
        }
    }

    private static JobContext context(UUID eventId) {
        return new JobContext() {
            public UUID jobId() { return UUID.randomUUID(); }
            public String tenantId() { return TENANT; }
            public String createdBy() { return null; }
            public int attempt() { return 1; }
            @SuppressWarnings("unchecked")
            public <T> T payload(Class<T> type) { return (T) new WhatsAppInboundJob.Payload(eventId.toString()); }
            public void progress(int done, int total) { }
            public void result(Object result) { }
        };
    }
}
