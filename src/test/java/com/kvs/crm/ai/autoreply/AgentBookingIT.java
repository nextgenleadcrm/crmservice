package com.kvs.crm.ai.autoreply;

import com.kvs.core.messaging.JobContext;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.ai.config.AiRateLimiter;
import com.kvs.crm.ai.provider.AiGateway;
import com.kvs.crm.ai.provider.AiPrompt;
import com.kvs.crm.ai.provider.AiRawAnswer;
import com.kvs.crm.ai.provider.AiRawAnswer.Stop;
import com.kvs.crm.ai.provider.AiRawAnswer.Usage;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.channel.service.SettingsRateLimiter;
import com.kvs.crm.channel.service.WhatsAppClient;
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
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static com.kvs.crm.TestClockConfig.MONDAY_11_IST;
import static com.kvs.crm.routing.RoutingFixtures.MAIN_BRANCH;
import static com.kvs.crm.routing.RoutingFixtures.MANAGER;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static com.kvs.crm.routing.RoutingFixtures.cleanLeads;
import static com.kvs.crm.routing.RoutingFixtures.contact;
import static com.kvs.crm.routing.RoutingFixtures.lead;
import static com.kvs.crm.routing.RoutingFixtures.nextPhone;
import static com.kvs.crm.routing.RoutingFixtures.tenantNumber;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The agent books an appointment itself, only after the customer agrees to a time it offered (docs/plans/21-ai-agents.md,
 * booking). A stub model and a stub WhatsApp; the clock says Monday 11:00 IST.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(com.kvs.crm.TestClockConfig.class)
class AgentBookingIT {

    static final String PNID = "1234567890";
    static final String HANDOVER = "Thank you for your message. Our team will reply to you here as soon as possible.";
    static final String FLOW = "4c.English Appointment";
    static final String DOCTOR = "Dr Agent Booking";
    static final String SETTING = "INSERT INTO acmedata.tenant_setting (name, value, updated_by, updated_at) VALUES ('ai_booking_enabled', 'true', ?, now())";

    @Autowired TestRestTemplate rest;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired AutoReplyJob job;
    @Autowired AiRateLimiter limiter;
    @Autowired SettingsRateLimiter settingsLimiter;
    @MockBean AiGateway gateway;
    @MockBean WhatsAppClient whatsapp;

    final AtomicInteger sent = new AtomicInteger();
    UUID contact;
    UUID conversation;
    UUID deal;
    UUID doctor;

    @BeforeEach
    void setUp() {
        clean();
        tenantNumber(jdbc, PNID, true);
        contact = contact(jdbc, nextPhone(), null);
        conversation = jdbc.queryForObject("INSERT INTO acmedata.conversations (tenant_id, contact_id, branch_id, phone_number_id, last_inbound_at) "
                + "VALUES (?, ?, ?, ?, ?) RETURNING id", UUID.class, TENANT, contact, MAIN_BRANCH, PNID, at(0));
        deal = lead(jdbc, contact, null);
        jdbc.update("UPDATE acmedata.deals SET conversation_id = ? WHERE id = ?", conversation, deal);
        jdbc.update("INSERT INTO acmedata.lead_routing (deal_id, tenant_id, queued_at, sla_due_at) VALUES (?, ?, ?, ?)", deal, TENANT, at(0), at(300));
        doctor = doctorAtMainBranch();
        when(whatsapp.sendText(any(), any(), any())).thenAnswer(i -> "wamid.ai." + UUID.randomUUID() + sent.incrementAndGet());
        assertThat(save("indiaConfirmed", true, "enabled", true, "autoReply", true).getBody()).containsEntry("autoReply", true);
    }

    @AfterEach
    void tearDown() {
        clean();
    }

    private void clean() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM acmedata.job");
        jdbc.update("DELETE FROM acmedata.ai_config");
        jdbc.update("DELETE FROM acmedata.ai_usage_log");
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'ai'");
        jdbc.update("DELETE FROM acmedata.tenant_setting WHERE name = 'ai_booking_enabled'");
        jdbc.update("DELETE FROM acmedata.doctor_time_off WHERE doctor_id IN (SELECT id FROM acmedata.doctor WHERE name = ?)", DOCTOR);
        jdbc.update("DELETE FROM acmedata.doctor_schedule WHERE doctor_id IN (SELECT id FROM acmedata.doctor WHERE name = ?)", DOCTOR);
        jdbc.update("DELETE FROM acmedata.doctor WHERE name = ?", DOCTOR);
        jdbc.update("DELETE FROM acmedata.flow WHERE name = ?", FLOW);
        limiter.reset();
        settingsLimiter.reset();
    }

    // ----- helpers -----

    private static Timestamp at(int seconds) {
        return Timestamp.from(MONDAY_11_IST.plusSeconds(seconds));
    }

    /** An active doctor at the main branch, Monday to Saturday 10:00 to 19:00 */
    private UUID doctorAtMainBranch() {
        UUID id = jdbc.queryForObject("INSERT INTO acmedata.doctor (tenant_id, name, speciality, languages, slot_minutes, fee, active, branch_id) "
                + "VALUES (?, ?, 'General physician', '{en}', 15, 500.00, true, ?) RETURNING id", UUID.class, TENANT, DOCTOR, MAIN_BRANCH);
        for (int dow = 1; dow <= 6; dow++) {
            jdbc.update("INSERT INTO acmedata.doctor_schedule (tenant_id, doctor_id, day_of_week, start_time, end_time) "
                    + "VALUES (?, ?, ?, time '10:00', time '19:00')", TENANT, id, dow);
        }
        return id;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ResponseEntity<Map<String, Object>> call(String who, HttpMethod method, String path, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(auth.login(who, "Password@123").accessToken());
        headers.setContentType(MediaType.APPLICATION_JSON);
        return (ResponseEntity) rest.exchange("/api/v1" + path, method, new HttpEntity<>(body, headers), Map.class);
    }

    private ResponseEntity<Map<String, Object>> save(Object... overrides) {
        Map<String, Object> body = new HashMap<>(Map.of("provider", "BEDROCK", "model", "in.anthropic.claude-haiku-5-5", "apiKey", "sk-booking-it"));
        for (int i = 0; i < overrides.length; i += 2) {
            body.put((String) overrides[i], overrides[i + 1]);
        }
        return call("admin@test", HttpMethod.PUT, "/ai/config", body);
    }

    private UUID says(String text, int seconds) {
        return jdbc.queryForObject("INSERT INTO acmedata.messages (tenant_id, conversation_id, sender_type, content_text, message_id, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?) RETURNING id", UUID.class, TENANT, conversation, "customer", text, "wamid.in." + UUID.randomUUID(), at(seconds));
    }

    /** The model's answer; {@code slot} is the code the reply offers or the booking books */
    private static AiRawAnswer raw(String action, String reply, String reason, String slot) {
        return new AiRawAnswer(Stop.DONE, "{\"action\":\"%s\",\"reply\":\"%s\",\"reason\":\"%s\",\"language\":\"en\",\"slot\":\"%s\"}"
                .formatted(action, reply, reason, slot), new Usage(100, 20, 5, 900));
    }

    private void modelSays(String action, String reply, String reason, String slot) {
        when(gateway.generate(any(), any())).thenReturn(raw(action, reply, reason, slot));
    }

    private void run(UUID message) {
        TenantContext.runAs(TENANT, () -> job.run(new JobContext() {
            @Override public UUID jobId() { return UUID.randomUUID(); }
            @Override public String tenantId() { return TENANT; }
            @Override public String createdBy() { return null; }
            @Override public int attempt() { return 1; }
            @Override public <T> T payload(Class<T> type) { return type.cast(new AutoReplyJob.Payload(message.toString(), 0)); }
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

    /** The English appointment flow, reduced to a start and an end: a run of it is what these tests look for */
    private UUID appointmentFlow() {
        UUID flow = jdbc.queryForObject("INSERT INTO acmedata.flow (tenant_id, name, trigger_type, status, entry_node_key) "
                + "VALUES (?, ?, 'MANUAL', 'ACTIVE', 'start') RETURNING id", UUID.class, TENANT, FLOW);
        jdbc.update("INSERT INTO acmedata.flow_node (flow_id, node_key, node_type, config) VALUES (?, 'start', 'start', CAST(? AS jsonb))",
                flow, "{\"next\": \"done\"}");
        jdbc.update("INSERT INTO acmedata.flow_node (flow_id, node_key, node_type, config) VALUES (?, 'done', 'end', CAST('{}' AS jsonb))", flow);
        return flow;
    }

    private int flowRuns(UUID flow) {
        return jdbc.queryForObject("SELECT count(*) FROM acmedata.flow_run WHERE deal_id = ? AND flow_id = ?", Integer.class, deal, flow);
    }

    private void bookingOn() {
        jdbc.update(SETTING, MANAGER);
    }

    private int appointments() {
        return jdbc.queryForObject("SELECT count(*) FROM acmedata.appointment WHERE deal_id = ?", Integer.class, deal);
    }

    private Map<String, Object> offer() {
        return jdbc.queryForMap("SELECT ai_offer_doctor_id, ai_offer_start_at, ai_offer_expires_at, ai_paused, ai_handoff_reason "
                + "FROM acmedata.conversations c WHERE c.id = ?", conversation);
    }

    /** The agent offers the earliest time; the customer's reply is the first text, the time is the server's words */
    private void offerTheFirstFreeTime() {
        modelSays("reply", "Shall I book this time for you?", "none", "S1");
        run(says("I want an appointment", 0));
    }

    // ----- the offer and the booking -----

    @Test
    void theAgentBooksOnlyAfterTheCustomerAgreesToTheOfferedTime() {
        bookingOn();
        offerTheFirstFreeTime();

        // The offer is stored, the appointment is not written yet, and the text carries the server's time
        assertThat(appointments()).isZero();
        assertThat(offer()).containsEntry("ai_offer_doctor_id", doctor);
        assertThat(texts()).singleElement().asString().contains("Shall I book this time for you?")
                .contains("Appointment: " + DOCTOR).contains("(India time)");

        // The customer agrees: the agent books the stored time and confirms it
        modelSays("book", "Your appointment is booked.", "none", "");
        run(says("Yes, please book it", 60));

        assertThat(appointments()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT source || ' ' || status FROM acmedata.appointment WHERE deal_id = ?", String.class, deal))
                .isEqualTo("BOT BOOKED");
        assertThat(jdbc.queryForObject("SELECT doctor_id FROM acmedata.deals WHERE id = ?", UUID.class, deal)).isEqualTo(doctor);
        assertThat(texts().get(1)).startsWith("Your appointment is booked.").contains("Appointment: " + DOCTOR);
        assertThat(offer()).containsEntry("ai_offer_doctor_id", null).containsEntry("ai_paused", false);
    }

    @Test
    void aBookingWithNoOfferedTimeStartsTheAppointmentFlow() {
        UUID flow = appointmentFlow();
        bookingOn();
        modelSays("book", "Your appointment is booked.", "none", "");
        run(says("Book me tomorrow at 5", 0));

        assertThat(appointments()).isZero();
        assertThat(flowRuns(flow)).isEqualTo(1);
        assertThat(texts()).isEmpty();
        assertThat(offer()).containsEntry("ai_paused", false);
    }

    @Test
    void aBookingWithNoFlowToStartIsHandedToAPerson() {
        bookingOn();
        modelSays("book", "Your appointment is booked.", "none", "");
        run(says("Book me tomorrow at 5", 0));

        assertThat(appointments()).isZero();
        assertThat(texts()).singleElement().isEqualTo(HANDOVER);
        assertThat(offer()).containsEntry("ai_paused", true).containsEntry("ai_handoff_reason", "booking");
    }

    @Test
    void aTimeTakenAfterTheOfferStartsTheFlowAndNothingIsBooked() {
        UUID flow = appointmentFlow();
        bookingOn();
        offerTheFirstFreeTime();
        java.time.Instant start = ((Timestamp) jdbc.queryForObject("SELECT ai_offer_start_at FROM acmedata.conversations WHERE id = ?",
                Timestamp.class, conversation)).toInstant();
        // A time off covers the offered slot, as a person's booking could
        jdbc.update("INSERT INTO acmedata.doctor_time_off (tenant_id, doctor_id, starts_at, ends_at) VALUES (?, ?, ?, ?)",
                TENANT, doctor, Timestamp.from(start.minus(Duration.ofMinutes(5))), Timestamp.from(start.plus(Duration.ofMinutes(30))));

        modelSays("book", "Your appointment is booked.", "none", "");
        run(says("Yes", 60));

        assertThat(appointments()).isZero();
        assertThat(flowRuns(flow)).isEqualTo(1);
        assertThat(texts()).hasSize(1);
        assertThat(offer()).containsEntry("ai_offer_doctor_id", null).containsEntry("ai_paused", false);
    }

    @Test
    void aReplyThatOffersNoTimeEndsTheOfferThatWasWaiting() {
        bookingOn();
        offerTheFirstFreeTime();
        modelSays("reply", "No problem. Which day would suit you?", "none", "");
        run(says("Not that time", 60));

        assertThat(offer()).containsEntry("ai_offer_doctor_id", null);
        assertThat(texts().get(1)).isEqualTo("No problem. Which day would suit you?");
        assertThat(appointments()).isZero();
    }

    @Test
    void aCodeThatIsNotOnTheListStartsTheAppointmentFlow() {
        UUID flow = appointmentFlow();
        bookingOn();
        modelSays("reply", "We have a slot at 3 am.", "none", "S99");
        run(says("Any time at night?", 0));

        assertThat(offer()).containsEntry("ai_offer_doctor_id", null).containsEntry("ai_paused", false);
        assertThat(flowRuns(flow)).isEqualTo(1);
        assertThat(texts()).isEmpty();
    }

    // ----- switched off: nothing changes -----

    @Test
    void withBookingOffTheModelSeesNoTimesAndNothingIsStored() {
        modelSays("reply", "Shall I book this time?", "none", "S1");
        run(says("I want an appointment", 0));

        ArgumentCaptor<AiPrompt> prompt = ArgumentCaptor.forClass(AiPrompt.class);
        verify(gateway).generate(any(), prompt.capture());
        assertThat(prompt.getValue().dynamicSystem()).doesNotContain("BOOKABLE TIMES");
        assertThat(prompt.getValue().stableSystem()).doesNotContain("BOOKING. Only when");
        // The reply goes out as it is, and no time is kept
        assertThat(texts()).singleElement().asString().contains("Shall I book this time?").doesNotContain("Appointment:");
        assertThat(offer()).containsEntry("ai_offer_doctor_id", null);
        assertThat(appointments()).isZero();
    }

    @Test
    void aBookingIsNotRepeatedWhenTheJobRunsAgain() {
        bookingOn();
        offerTheFirstFreeTime();
        // The confirmation cannot be sent, but the appointment is written before the send
        doThrow(new IllegalStateException("WhatsApp is down")).when(whatsapp).sendText(any(), any(), any());
        modelSays("book", "Your appointment is booked.", "none", "");
        UUID yes = says("Yes", 60);
        run(yes);
        run(yes);

        assertThat(appointments()).isEqualTo(1);
    }
}
