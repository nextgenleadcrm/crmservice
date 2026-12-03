package com.kvs.crm.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.messaging.JobContext;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.channel.job.WhatsAppInboundJob;
import com.kvs.crm.channel.service.WebhookIntake;
import com.kvs.crm.channel.repo.WebhookEventRepository;
import com.kvs.crm.contact.entity.Contact;
import com.kvs.crm.contact.repo.ContactRepository;
import com.kvs.crm.inbox.entity.Conversation;
import com.kvs.crm.inbox.repo.ConversationRepository;
import com.kvs.crm.inbox.repo.MessageRepository;
import com.kvs.crm.sales.entity.Deal;
import com.kvs.crm.sales.repo.DealRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The inbound path against the real wacrm_test database: intake, then the job, as the worker would run them.
 * Synthetic payloads: they follow Meta's documented shape but are not captured from a real number.
 * The HTTP layer (the GET handshake and the signed POST) is tested separately, once the webhook path is decided.
 */
@SpringBootTest
@ActiveProfiles("test")
@org.springframework.context.annotation.Import(com.kvs.crm.TestClockConfig.class)
class WhatsAppInboundIT {

    static final String TENANT = "b7e2c0a4-6f1d-4a3e-9c5b-0a0c0ac0ffee";
    static final String SCHEMA = "acmedata";

    @Autowired WebhookIntake intake;
    @Autowired WhatsAppInboundJob job;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired ContactRepository contacts;
    @Autowired ConversationRepository conversations;
    @Autowired MessageRepository messages;
    @Autowired DealRepository deals;
    @Autowired WebhookEventRepository events;

    @BeforeEach
    void cleanTenant() {
        // Only the rows these tests create. Pipelines, stages and skills from the seed stay.
        jdbc.execute("DELETE FROM " + SCHEMA + ".webhook_event");
        jdbc.execute("DELETE FROM " + SCHEMA + ".job");
        // Routing history and reps' load counters too, so each test starts with every rep idle
        com.kvs.crm.routing.RoutingFixtures.cleanLeads(jdbc);
        // The numbers the payloads arrive on are the tenant's, on the main branch
        com.kvs.crm.routing.RoutingFixtures.tenantNumber(jdbc, "1234567890", true);
        com.kvs.crm.routing.RoutingFixtures.tenantNumber(jdbc, "1472233762638906", false);
    }

    private static String message(String id, String from, String name, String text) {
        return """
                {"object":"whatsapp_business_account","entry":[{"id":"waba-1","changes":[{"field":"messages","value":{
                  "messaging_product":"whatsapp",
                  "metadata":{"display_phone_number":"15550000000","phone_number_id":"1234567890"},
                  "contacts":[{"profile":{"name":"%s"},"wa_id":"%s"}],
                  "messages":[{"from":"%s","id":"%s","timestamp":"1801000000","type":"text","text":{"body":"%s"}}]
                }}]}]}""".formatted(name, from, from, id, text);
    }

    private UUID store(String body) {
        return TenantContext.callAs(TENANT, () -> intake.store("WHATSAPP", body.getBytes(java.nio.charset.StandardCharsets.UTF_8), WhatsAppInboundJob.TYPE));
    }

    private void runJob(UUID eventId) throws Exception {
        TenantContext.runAs(TENANT, () -> {
            try {
                job.run(context(eventId));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** The minimal context the worker would give the handler */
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

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + "." + table, Long.class);
    }

    @Test
    void intakeAndJobAreOneUnitOfWork() {
        // A null job type makes the job insert fail after the event insert: the event must be rolled back too
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () ->
                intake.store("WHATSAPP", message("wamid.X1", "919900000111", "Ravi", "Hi").getBytes(java.nio.charset.StandardCharsets.UTF_8), null)))
                .isInstanceOf(RuntimeException.class);
        assertThat(count("webhook_event")).isZero();
        assertThat(count("job")).isZero();
    }

    @Test
    void newSenderCreatesContactConversationMessageAndOpenLead() throws Exception {
        UUID event = store(message("wamid.A1", "919900000111", "Ravi Kumar", "Price for Product A?"));
        assertThat(count("webhook_event")).isEqualTo(1);
        assertThat(count("job")).isEqualTo(1);

        runJob(event);

        assertThat(count("contacts")).isEqualTo(1);
        assertThat(count("conversations")).isEqualTo(1);
        assertThat(count("messages")).isEqualTo(1);
        assertThat(count("deals")).isEqualTo(1);

        Contact contact = TenantContext.callAs(TENANT, () -> contacts.findFirstByPhoneNormalized("919900000111")).orElseThrow();
        assertThat(contact.getPhone()).isEqualTo("+919900000111");
        assertThat(contact.getName()).isEqualTo("Ravi Kumar");
        // The first message is the customer's consent, at the (fixed) time it was handled
        assertThat(contact.getConsentAt()).isEqualTo(com.kvs.crm.TestClockConfig.MONDAY_11_IST);

        Deal lead = TenantContext.callAs(TENANT, () -> deals.findAll()).get(0);
        assertThat(lead.getStatus()).isEqualTo("open");
        assertThat(lead.getChannel()).isEqualTo("WHATSAPP");
        // Routed on arrival: Monday 11:00 IST, all reps in shift and idle, so the lowest user ID (Ravi) takes it
        assertThat(lead.getAssignedTo()).isEqualTo(com.kvs.crm.routing.RoutingFixtures.RAVI);
        assertThat(jdbc.queryForObject(
                "SELECT s.code FROM " + SCHEMA + ".pipeline_stages s WHERE s.id = ?", String.class, lead.getStageId()))
                .isEqualTo("NEW");

        Conversation conversation = TenantContext.callAs(TENANT, () -> conversations.findById(lead.getConversationId())).orElseThrow();
        assertThat(conversation.getUnreadCount()).isEqualTo(1);
        assertThat(conversation.getLastInboundAt()).isNotNull();
        assertThat(jdbc.queryForObject("SELECT processed_at IS NOT NULL FROM " + SCHEMA + ".webhook_event", Boolean.class)).isTrue();
    }

    @Test
    void stopOptsTheCustomerOutOfBroadcastsAndStillReachesTheRep() throws Exception {
        runJob(store(message("wamid.S1", "919900000111", "Ravi Kumar", "Hi")));
        runJob(store(message("wamid.S2", "919900000111", "Ravi Kumar", "STOP")));

        assertThat(jdbc.queryForObject("SELECT opted_out_at IS NOT NULL FROM " + SCHEMA + ".contacts", Boolean.class)).isTrue();
        assertThat(count("messages")).isEqualTo(2);
    }

    @Test
    void existingOpenLeadIsReusedAndNewMessageJoinsTheConversation() throws Exception {
        runJob(store(message("wamid.B1", "919900000111", "Ravi Kumar", "Hi")));
        runJob(store(message("wamid.B2", "919900000111", "Ravi Kumar", "Still interested")));

        assertThat(count("contacts")).isEqualTo(1);
        assertThat(count("conversations")).isEqualTo(1);
        assertThat(count("messages")).isEqualTo(2);
        assertThat(count("deals")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT unread_count FROM " + SCHEMA + ".conversations", Integer.class)).isEqualTo(2);
    }

    @Test
    void consentKeepsTheTimeOfTheFirstMessage() throws Exception {
        runJob(store(message("wamid.K1", "919900000111", "Ravi Kumar", "Hi")));
        java.time.Instant first = java.time.Instant.parse("2026-01-01T00:00:00Z");
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET consent_at = ?", java.sql.Timestamp.from(first));

        runJob(store(message("wamid.K2", "919900000111", "Ravi Kumar", "Still there?")));

        assertThat(jdbc.queryForObject("SELECT consent_at FROM " + SCHEMA + ".contacts", java.sql.Timestamp.class).toInstant())
                .isEqualTo(first);
    }

    @Test
    void duplicateDeliveryChangesNothing() throws Exception {
        runJob(store(message("wamid.C1", "919900000111", "Ravi Kumar", "Hi")));
        // Meta retries the same message: a second event with the same message ID
        runJob(store(message("wamid.C1", "919900000111", "Ravi Kumar", "Hi")));

        assertThat(count("messages")).isEqualTo(1);
        assertThat(count("deals")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT unread_count FROM " + SCHEMA + ".conversations", Integer.class)).isEqualTo(1);
    }

    @Test
    void statusUpdatesOnlyMoveForward() throws Exception {
        runJob(store(message("wamid.D1", "919900000111", "Ravi Kumar", "Hi")));
        // An outbound row we stored earlier would be sent and then delivered; here we only check the rules on the inbound row
        String status = """
                {"entry":[{"changes":[{"value":{"statuses":[
                  {"id":"wamid.D1","status":"%s","timestamp":"1801000001","recipient_id":"919900000111"}]}}]}]}""";
        // Inbound rows start as delivered (rank 2). read advances it; a later delivered must not move it back.
        runJob(store(status.formatted("read")));
        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".messages WHERE message_id = 'wamid.D1'", String.class)).isEqualTo("read");
        runJob(store(status.formatted("delivered")));
        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".messages WHERE message_id = 'wamid.D1'", String.class)).isEqualTo("read");
    }

    @Test
    void statusForUnknownMessageIsANoOp() throws Exception {
        String unknown = """
                {"entry":[{"changes":[{"value":{"statuses":[
                  {"id":"wamid.NOPE","status":"read","timestamp":"1801000002","recipient_id":"919900000111"}]}}]}]}""";
        runJob(store(unknown));
        assertThat(count("messages")).isZero();
        assertThat(count("webhook_event")).isEqualTo(1);
    }

    @Test
    void intakeRefusesBodiesThatAreNotJson() {
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () ->
                intake.store("WHATSAPP", "not json".getBytes(java.nio.charset.StandardCharsets.UTF_8), WhatsAppInboundJob.TYPE)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theConversationKeepsTheNumberTheCustomerLastWroteTo() throws Exception {
        runJob(store(message("wamid.N1", "919900000222", "Meena Test", "Hi")));
        assertThat(jdbc.queryForObject("SELECT c.phone_number_id FROM " + SCHEMA + ".conversations c JOIN " + SCHEMA
                + ".contacts ct ON ct.id = c.contact_id WHERE ct.phone_normalized LIKE '%9900000222'", String.class)).isEqualTo("1234567890");

        // The same customer writes to the other business number: replies now go out from that one
        runJob(store(message("wamid.N2", "919900000222", "Meena Test", "Hello again").replace("1234567890", "1472233762638906")));
        assertThat(jdbc.queryForObject("SELECT c.phone_number_id FROM " + SCHEMA + ".conversations c JOIN " + SCHEMA
                + ".contacts ct ON ct.id = c.contact_id WHERE ct.phone_normalized LIKE '%9900000222'", String.class)).isEqualTo("1472233762638906");
    }

}
