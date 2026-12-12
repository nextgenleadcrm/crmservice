package com.kvs.crm.automation;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.automation.service.FlowEngine;
import com.kvs.crm.channel.service.WhatsAppClient;
import com.kvs.crm.booking.service.AppointmentService;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.routing.service.BusinessHours;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What flows do beyond the bot (plan 16, Phase 1): asking again, Hindi texts, conditions, set_field, messages, end */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class FlowEngineIT {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;
    /** A second branch of the tenant, for the doctor tests; it and its doctors are removed after each test */
    static final UUID OTHER_BRANCH = UUID.fromString("33333333-0000-4000-8000-000000000003");
    /** A speciality only these tests use: its product code (the slug) is PRODUCT, and no seeded doctor has it */
    static final String SPECIALITY = "Flow test care";
    static final String PRODUCT = "flow-test-care";

    @Autowired FlowEngine flows;
    @Autowired JdbcTemplate jdbc;
    @Autowired BusinessHours hours;
    @Autowired AppointmentService appointments;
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
        contact = contact(jdbc, "+919900000556", null);
        conversation = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, last_inbound_at) "
                + "VALUES (?, ?, ?, ?) RETURNING id", UUID.class, TENANT, contact, MAIN_BRANCH, Timestamp.from(NOW));
        deal = lead(jdbc, contact, null);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET conversation_id = ? WHERE id = ?", conversation, deal);
        // Each send gets its own message id, as from Meta (messages.message_id is unique)
        when(whatsapp.sendButtons(anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.B1", "wamid.B2", "wamid.B3");
        when(whatsapp.sendText(anyString(), anyString(), anyString())).thenReturn("wamid.T1", "wamid.T2", "wamid.T3");
        when(whatsapp.sendList(anyString(), anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.L1", "wamid.L2", "wamid.L3", "wamid.L4");
        jdbc.update("DELETE FROM " + SCHEMA + ".doctor_schedule WHERE doctor_id IN (SELECT id FROM " + SCHEMA + ".doctor WHERE speciality = ?)", SPECIALITY);
        jdbc.update("DELETE FROM " + SCHEMA + ".doctor WHERE speciality = ?", SPECIALITY);
        jdbc.update("INSERT INTO " + SCHEMA + ".branch (id, tenant_id, code, name) VALUES (?, ?, 'TEST-FLOW-OTHER', 'TEST flow other branch') "
                + "ON CONFLICT (id) DO NOTHING", OTHER_BRANCH, TENANT);
    }

    @AfterEach
    void tearDown() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".doctor_schedule WHERE doctor_id IN (SELECT id FROM " + SCHEMA + ".doctor WHERE speciality = ?)", SPECIALITY);
        jdbc.update("DELETE FROM " + SCHEMA + ".doctor WHERE speciality = ?", SPECIALITY);
        jdbc.update("DELETE FROM " + SCHEMA + ".branch WHERE id = ?", OTHER_BRANCH);
    }

    /**
     * start → ask (Yes / No, saved as the language) → is_hindi? → yes: thanks_hi (message) → done (end); no: set product → route.
     * Asks again twice on a reply that matches nothing, then routes.
     */
    private void testFlow(String policy) {
        UUID flow = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key, fallback_policy) "
                + "VALUES (?, 'Test flow', 'ACTIVE', 'NEW_LEAD', 'start', CAST(? AS jsonb)) RETURNING id", UUID.class, TENANT, policy);
        node(flow, "start", "start", "{\"next\":\"ask\"}");
        node(flow, "ask", "send_buttons", "{\"text\":{\"en\":\"Hindi?\",\"hi\":\"हिन्दी?\"},\"save_to\":\"contact.language\",\"buttons\":["
                + "{\"reply_id\":\"yes\",\"title\":{\"en\":\"Yes\",\"hi\":\"हाँ\"},\"value\":\"hi\",\"next\":\"is_hindi\"},"
                + "{\"reply_id\":\"no\",\"title\":\"No\",\"value\":\"en\",\"next\":\"is_hindi\"}]}");
        node(flow, "is_hindi", "condition", "{\"subject\":\"contact.language\",\"operator\":\"equals\",\"value\":\"hi\","
                + "\"true_next\":\"thanks\",\"false_next\":\"set_product\"}");
        node(flow, "thanks", "send_message", "{\"text\":\"धन्यवाद {{contact.firstName}}\",\"next\":\"done\"}");
        node(flow, "done", "end", "{}");
        node(flow, "set_product", "set_field", "{\"field\":\"lead.product\",\"value\":\"product-a\",\"next\":\"to_rep\"}");
        node(flow, "to_rep", "route", "{}");
    }

    private void node(UUID flow, String key, String type, String config) {
        jdbc.update("INSERT INTO " + SCHEMA + ".flow_node (flow_id, node_key, node_type, config) VALUES (?, ?, ?, CAST(? AS jsonb))",
                flow, key, type, config);
    }

    private String status() {
        return jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".flow_run WHERE contact_id = ?", String.class, contact);
    }

    private UUID owner() {
        return jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal);
    }

    @Test
    void anUnknownReplyIsAskedAgainTwiceThenTheLeadIsRouted() {
        testFlow("{\"onUnknownReply\":\"REPROMPT\",\"maxReprompts\":2,\"timeoutMinutes\":2,\"onExhaust\":\"ROUTE\"}");
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, null, NOW));
        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "maybe", NOW));
        assertThat(status()).isEqualTo("ACTIVE");
        verify(whatsapp, times(3)).sendButtons(anyString(), anyString(), anyString(), anyList());
        assertThat(owner()).isNull();

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, null, NOW));
        assertThat(status()).isEqualTo("ROUTED");
        assertThat(owner()).isNotNull();
    }

    @Test
    void aHindiAnswerLeadsToAHindiMessageAndTheEnd() {
        testFlow("{}");
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET name = 'Asha Verma' WHERE id = ?", contact);
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "yes", NOW));

        verify(whatsapp).sendText(anyString(), anyString(), eq("धन्यवाद Asha"));
        assertThat(status()).isEqualTo("COMPLETED");
        // An end step leaves the lead where it is: not routed
        assertThat(owner()).isNull();
    }

    @Test
    void theOtherAnswerSetsAFieldAndRoutes() {
        testFlow("{}");
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "no", NOW));

        assertThat(jdbc.queryForObject("SELECT product FROM " + SCHEMA + ".deals WHERE id = ?", String.class, deal)).isEqualTo("product-a");
        assertThat(status()).isEqualTo("ROUTED");
        assertThat(owner()).isNotNull();
    }

    @Test
    void aRunWaitsForItsFlowsTimeout() {
        testFlow("{\"timeoutMinutes\":10}");
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        assertThat(TenantContext.callAs(TENANT, () -> flows.expireStale(NOW.plusSeconds(9 * 60)))).isZero();
        assertThat(TenantContext.callAs(TENANT, () -> flows.expireStale(NOW.plusSeconds(11 * 60)))).isEqualTo(1);
        assertThat(status()).isEqualTo("TIMED_OUT");
        assertThat(owner()).isNotNull();
    }

    @Test
    void withoutAnActiveFlowNothingStarts() {
        assertThat(TenantContext.callAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW))).isFalse();
    }

    // ---- doctors: a doctor works at one branch, so a lead only sees and gets the doctors of its own branch ----

    /** start → the doctors of the lead's product (save_to lead.doctor), then route */
    private void doctorFlow(String whenOne) {
        UUID flow = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key, fallback_policy) "
                + "VALUES (?, 'Doctor test flow', 'ACTIVE', 'NEW_LEAD', 'start', CAST('{}' AS jsonb)) RETURNING id", UUID.class, TENANT);
        node(flow, "start", "start", "{\"next\":\"ask_doctor\"}");
        node(flow, "ask_doctor", "send_list", "{\"source\":\"doctors\",\"save_to\":\"lead.doctor\",\"when_one\":\"" + whenOne
                + "\",\"text\":{\"en\":\"Which doctor?\"},\"next\":\"route\",\"empty_next\":\"route\"}");
        node(flow, "route", "route", "{}");
    }

    private UUID doctorAt(UUID branch, String name) {
        return jdbc.queryForObject("INSERT INTO " + SCHEMA + ".doctor (tenant_id, name, speciality, languages, slot_minutes, fee, active, branch_id) "
                + "VALUES (?, ?, ?, '{en}', 15, 500.00, true, ?) RETURNING id", UUID.class, TENANT, name, SPECIALITY, branch);
    }

    private UUID doctorOf() {
        return jdbc.queryForObject("SELECT doctor_id FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal);
    }

    @Test
    void aDoctorAtAnotherBranchIsNotOfferedToTheLead() {
        UUID here = doctorAt(MAIN_BRANCH, "Dr Flow Here");
        doctorAt(OTHER_BRANCH, "Dr Flow Elsewhere");
        jdbc.update("UPDATE " + SCHEMA + ".deals SET product = ? WHERE id = ?", PRODUCT, deal);
        doctorFlow("pick");

        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        // Only the doctor at the lead's branch is in the list, so "pick" takes that one without a question
        assertThat(doctorOf()).isEqualTo(here);
        assertThat(status()).isEqualTo("ROUTED");
        // Nobody holds the product's skill, so routing relaxes the skill rule: the lead still gets an owner
        assertThat(owner()).isNotNull();
    }

    @Test
    void aCraftedReplyNamingADoctorAtAnotherBranchIsNotSaved() {
        doctorAt(MAIN_BRANCH, "Dr Flow Here");
        UUID elsewhere = doctorAt(OTHER_BRANCH, "Dr Flow Elsewhere");
        jdbc.update("UPDATE " + SCHEMA + ".deals SET product = ? WHERE id = ?", PRODUCT, deal);
        doctorFlow("ask");
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));
        assertThat(status()).isEqualTo("ACTIVE");

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "doc:" + elsewhere, NOW));

        // The reply's doctor is checked where it is saved: not at this branch, so the lead keeps no doctor and goes on
        assertThat(doctorOf()).isNull();
        assertThat(status()).isEqualTo("ROUTED");
    }

    /** start → is_open? → yes: ask; no: after_hours_text (the hours and the next opening) → ask. As the Lead intake starter. */
    private UUID afterHoursFlow() {
        UUID flow = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key) "
                + "VALUES (?, 'Test flow', 'ACTIVE', 'NEW_LEAD', 'start') RETURNING id", UUID.class, TENANT);
        node(flow, "start", "start", "{\"next\":\"is_open\"}");
        node(flow, "is_open", "condition", "{\"subject\":\"business.open\",\"operator\":\"equals\",\"value\":\"true\","
                + "\"true_next\":\"ask\",\"false_next\":\"after_hours_text\"}");
        node(flow, "after_hours_text", "send_message", "{\"text\":\"Open {{business.hours}}. Back {{business.opening}}.\",\"next\":\"ask\"}");
        node(flow, "ask", "send_buttons", "{\"text\":\"Hindi?\",\"buttons\":[{\"reply_id\":\"yes\",\"title\":\"Yes\",\"next\":\"to_rep\"}]}");
        node(flow, "to_rep", "route", "{}");
        return flow;
    }

    @Test
    void outsideBusinessHoursTheFlowSendsTheAfterHoursTextThenAsks() {
        afterHoursFlow();
        Instant monday21 = Instant.parse("2026-12-07T15:30:00Z");
        String expected = TenantContext.callAs(TENANT, () -> "Open " + hours.week().describe() + ". Back " + hours.week().describeOpening(monday21) + ".");
        assertThat(TenantContext.callAs(TENANT, () -> flows.handlesAfterHours(deal))).isTrue();

        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, monday21));

        verify(whatsapp).sendText(anyString(), anyString(), eq(expected));
        verify(whatsapp).sendButtons(anyString(), anyString(), anyString(), anyList());
        assertThat(status()).isEqualTo("ACTIVE");
    }

    @Test
    void inBusinessHoursTheAfterHoursTextIsSkipped() {
        afterHoursFlow();
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        verify(whatsapp, never()).sendText(anyString(), anyString(), anyString());
        verify(whatsapp).sendButtons(anyString(), anyString(), anyString(), anyList());
    }

    @Test
    void aFlowWithoutAnHoursCheckLeavesTheAfterHoursReplyToTheInboundProcessor() {
        testFlow("{}");
        assertThat(TenantContext.callAs(TENANT, () -> flows.handlesAfterHours(deal))).isFalse();
    }

    // ---- booking in a flow: the lead's doctor's free days and times, then the booking and its confirmation ----

    /** The Tuesday after the fixed Monday clock, 2026-12-08 */
    static final String TUESDAY = "2026-12-08";
    /** 10:00 IST on that Tuesday, as epoch seconds (the id of the first time in the list) */
    static final long TUESDAY_10 = Instant.parse("2026-12-08T04:30:00Z").getEpochSecond();

    /** A doctor of the lead's branch, free on Tuesdays from 10:00 to 13:00 (12 slots of 15 minutes), chosen by the lead */
    private UUID bookableDoctor() {
        UUID doctor = doctorAt(MAIN_BRANCH, "Dr Flow Bookable");
        jdbc.update("INSERT INTO " + SCHEMA + ".doctor_schedule (tenant_id, doctor_id, day_of_week, start_time, end_time) "
                + "VALUES (?, ?, 2, time '10:00', time '13:00')", TENANT, doctor);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET doctor_id = ? WHERE id = ?", doctor, deal);
        return doctor;
    }

    /**
     * start → day list → time list → book_appointment → confirmation → route. A time that was just taken sends a notice and
     * asks for the day again; a lead with no days to choose from gets a notice and goes to a rep.
     */
    private void bookingFlow() {
        UUID flow = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key, fallback_policy) "
                + "VALUES (?, 'Booking test flow', 'ACTIVE', 'NEW_LEAD', 'start', CAST('{}' AS jsonb)) RETURNING id", UUID.class, TENANT);
        node(flow, "start", "start", "{\"next\":\"ask_day\"}");
        node(flow, "ask_day", "send_list", "{\"source\":\"days\",\"save_to\":\"vars.day\",\"text\":{\"en\":\"Which day?\"},"
                + "\"next\":\"ask_slot\",\"empty_next\":\"none\"}");
        node(flow, "ask_slot", "send_list", "{\"source\":\"slots\",\"save_to\":\"vars.slot\",\"text\":{\"en\":\"Which time?\"},\"next\":\"book\"}");
        node(flow, "book", "book_appointment", "{\"next\":\"confirm\",\"fail_next\":\"taken\"}");
        node(flow, "confirm", "send_message", "{\"text\":\"Booked with {{appointment.doctor}} on {{appointment.datetime}}\",\"next\":\"to_rep\"}");
        node(flow, "taken", "send_message", "{\"text\":\"That time was just taken\",\"next\":\"ask_day\"}");
        node(flow, "none", "send_message", "{\"text\":\"No free times\",\"next\":\"to_rep\"}");
        node(flow, "to_rep", "route", "{}");
    }

    /** The row ids of the n-th list sent, in order */
    @SuppressWarnings("unchecked")
    private List<Map<String, String>> sentList(int n) {
        ArgumentCaptor<List<Map<String, String>>> rows = ArgumentCaptor.forClass(List.class);
        verify(whatsapp, atLeastOnce()).sendList(anyString(), anyString(), anyString(), anyString(), rows.capture());
        return rows.getAllValues().get(n);
    }

    private List<Map<String, Object>> appointmentRows() {
        return jdbc.queryForList("SELECT status, source, booked_by, doctor_id, start_at FROM " + SCHEMA + ".appointment WHERE deal_id = ?", deal);
    }

    @Test
    void aCustomerPicksADayAndATimeAndIsBookedAndTold() {
        UUID doctor = bookableDoctor();
        bookingFlow();
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        // The day list: the two Tuesdays inside the booking horizon, each with its 12 free times
        assertThat(sentList(0)).extracting(r -> r.get("title")).containsExactly("Tue 8 Dec · 12 free", "Tue 15 Dec · 12 free");
        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "day:" + TUESDAY, NOW));

        // The time list: nine times and "More times"
        List<Map<String, String>> first = sentList(1);
        assertThat(first).hasSize(10);
        assertThat(first.get(0)).containsEntry("id", "slot:" + TUESDAY_10).containsEntry("title", "10:00 AM");
        assertThat(first.get(9)).containsEntry("id", "more:");
        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "more:", NOW));

        // The second page holds the last three, and no "More times"
        List<Map<String, String>> second = sentList(2);
        assertThat(second).extracting(r -> r.get("title")).containsExactly("12:15 PM", "12:30 PM", "12:45 PM");
        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, second.get(0).get("id"), NOW));

        // A real appointment, booked by the customer: source BOT, nobody signed in
        List<Map<String, Object>> booked = appointmentRows();
        assertThat(booked).hasSize(1);
        assertThat(booked.get(0)).containsEntry("status", "BOOKED").containsEntry("source", "BOT").containsEntry("booked_by", null)
                .containsEntry("doctor_id", doctor);
        Instant start = Instant.parse("2026-12-08T06:45:00Z");
        assertThat(((Timestamp) booked.get(0).get("start_at")).toInstant()).isEqualTo(start);
        // The confirmation names the doctor and the time, in the words the templates use
        verify(whatsapp).sendText(anyString(), anyString(), eq("Booked with Dr Flow Bookable on " + TemplateService.appointmentDateTime(start)));
        assertThat(status()).isEqualTo("ROUTED");
        assertThat(owner()).isNotNull();
    }

    @Test
    void aTimeTakenBetweenTheListAndThePickAsksForTheDayAgain() {
        bookableDoctor();
        bookingFlow();
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));
        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "day:" + TUESDAY, NOW));
        // Someone else books 10:00 while this customer is choosing
        UUID other = lead(jdbc, contact(jdbc, "+919900000557", null), null);
        UUID doctor = jdbc.queryForObject("SELECT doctor_id FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal);
        jdbc.update("INSERT INTO " + SCHEMA + ".appointment (tenant_id, deal_id, contact_id, doctor_id, start_at, end_at, status, source) "
                + "VALUES (?, ?, (SELECT contact_id FROM " + SCHEMA + ".deals WHERE id = ?), ?, ?, ?, 'BOOKED', 'REP')", TENANT, other, other, doctor,
                Timestamp.from(Instant.ofEpochSecond(TUESDAY_10)), Timestamp.from(Instant.ofEpochSecond(TUESDAY_10 + 15 * 60)));

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "slot:" + TUESDAY_10, NOW));

        verify(whatsapp).sendText(anyString(), anyString(), eq("That time was just taken"));
        verify(whatsapp, never()).sendText(anyString(), anyString(), org.mockito.ArgumentMatchers.startsWith("Booked with"));
        assertThat(appointmentRows()).isEmpty();
        // The day list is asked again, and the run waits for the customer
        assertThat(status()).isEqualTo("ACTIVE");
        verify(whatsapp, times(3)).sendList(anyString(), anyString(), anyString(), anyString(), anyList());
    }

    @Test
    void aLeadWithoutADoctorGetsANoticeAndGoesToARep() {
        bookingFlow();
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        verify(whatsapp).sendText(anyString(), anyString(), eq("No free times"));
        assertThat(appointmentRows()).isEmpty();
        assertThat(status()).isEqualTo("ROUTED");
        assertThat(owner()).isNotNull();
    }

    @Test
    void aLeadWithoutAProductIsOfferedTheDoctorsOfItsBranch() {
        UUID here = doctorAt(MAIN_BRANCH, "Dr Flow Here");
        doctorAt(OTHER_BRANCH, "Dr Flow Elsewhere");
        doctorFlow("ask");

        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        // No product was asked, so every active doctor of the lead's branch is offered (the seeded ones too), and none of another branch
        assertThat(sentList(0)).extracting(r -> r.get("title")).contains("Dr Flow Here").doesNotContain("Dr Flow Elsewhere");
        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "doc:" + here, NOW));
        assertThat(doctorOf()).isEqualTo(here);
        assertThat(status()).isEqualTo("ROUTED");
    }

    // ---- hand-over: a flow passes the customer to another flow (Lead intake to Product sale) ----

    /** A flow handed over to (MANUAL): which quantity? (saved on the lead), a thank-you naming it, then a rep */
    private UUID saleFlow(String status) {
        UUID flow = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key, fallback_policy) "
                + "VALUES (?, 'Sale test flow', ?, 'MANUAL', 'start', CAST('{}' AS jsonb)) RETURNING id", UUID.class, TENANT, status);
        node(flow, "start", "start", "{\"next\":\"ask_qty\"}");
        node(flow, "ask_qty", "send_list", "{\"source\":\"static\",\"save_to\":\"lead.quantity\",\"text\":\"How many?\",\"next\":\"thanks\","
                + "\"rows\":[{\"reply_id\":\"q1\",\"title\":\"1 pack\",\"value\":\"1\"},{\"reply_id\":\"q2\",\"title\":\"2 packs\",\"value\":\"2\"}]}");
        node(flow, "thanks", "send_message", "{\"text\":\"Thanks, {{lead.quantity}} noted\",\"next\":\"to_rep\"}");
        node(flow, "to_rep", "route", "{}");
        return flow;
    }

    /** start → ask (Buy / Other) → buy: hand over to the flow; other: route */
    private void handOverFlow(UUID target, String targetStatus) {
        UUID flow = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key, fallback_policy) "
                + "VALUES (?, 'Hand-over test flow', 'ACTIVE', 'NEW_LEAD', 'start', CAST('{}' AS jsonb)) RETURNING id", UUID.class, TENANT);
        node(flow, "start", "start", "{\"next\":\"ask\"}");
        node(flow, "ask", "send_buttons", "{\"text\":\"Buy?\",\"buttons\":[{\"reply_id\":\"buy\",\"title\":\"Buy\",\"next\":\"sale\"}]}");
        node(flow, "sale", "start_flow", "{\"flow\":\"" + target + "\"}");
    }

    private List<String> runStatuses() {
        return jdbc.queryForList("SELECT f.name || ':' || r.status FROM " + SCHEMA + ".flow_run r JOIN " + SCHEMA + ".flow f ON f.id = r.flow_id "
                + "WHERE r.contact_id = ? ORDER BY r.started_at, r.id", String.class, contact);
    }

    @Test
    void aFlowHandsTheCustomerOverAndTheNextAnswerGoesToTheOtherFlow() {
        UUID sale = saleFlow("ACTIVE");
        handOverFlow(sale, "ACTIVE");
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "buy", NOW));

        // The first run is completed, the second waits at its question: one active run for the customer
        assertThat(runStatuses()).containsExactlyInAnyOrder("Hand-over test flow:COMPLETED", "Sale test flow:ACTIVE");
        verify(whatsapp).sendList(anyString(), anyString(), eq("How many?"), anyString(), anyList());
        assertThat(jdbc.queryForObject("SELECT run_count FROM " + SCHEMA + ".flow WHERE id = ?", Integer.class, sale)).isEqualTo(1);

        // The next tap belongs to the new run: it saves the quantity on the lead, thanks, and routes
        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "q2", NOW));
        assertThat(jdbc.queryForObject("SELECT quantity FROM " + SCHEMA + ".deals WHERE id = ?", Integer.class, deal)).isEqualTo(2);
        verify(whatsapp).sendText(anyString(), anyString(), eq("Thanks, 2 noted"));
        assertThat(runStatuses()).containsExactlyInAnyOrder("Hand-over test flow:COMPLETED", "Sale test flow:ROUTED");
        assertThat(owner()).isNotNull();
    }

    @Test
    void aTargetThatIsNotActiveSendsTheLeadToARepInstead() {
        UUID sale = saleFlow("DRAFT");
        handOverFlow(sale, "DRAFT");
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "buy", NOW));

        assertThat(runStatuses()).containsExactlyInAnyOrder("Hand-over test flow:ROUTED");
        assertThat(owner()).isNotNull();
        verify(whatsapp, never()).sendList(anyString(), anyString(), eq("How many?"), anyString(), anyList());
    }

    /** A flow that only hands the customer on to another */
    private UUID relayFlow(String name, UUID to) {
        UUID flow = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key, fallback_policy) "
                + "VALUES (?, ?, 'ACTIVE', 'MANUAL', 'start', CAST('{}' AS jsonb)) RETURNING id", UUID.class, TENANT, name);
        node(flow, "start", "start", "{\"next\":\"pass\"}");
        node(flow, "pass", "start_flow", "{\"flow\":\"" + to + "\"}");
        return flow;
    }

    @Test
    void aHandOverCanFollowAnotherOutsideHoursToLeadIntakeToSale() {
        // Three flows in a row, as 1.Outside Workhour → 2.Lead intake → Product sale: two hand-overs, and the customer ends in the last
        UUID sale = saleFlow("ACTIVE");
        UUID middle = relayFlow("Second test flow", sale);
        handOverFlow(middle, "ACTIVE");
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "buy", NOW));

        assertThat(runStatuses()).containsExactlyInAnyOrder("Hand-over test flow:COMPLETED", "Second test flow:COMPLETED", "Sale test flow:ACTIVE");
        verify(whatsapp).sendList(anyString(), anyString(), eq("How many?"), anyString(), anyList());
    }

    @Test
    void twoFlowsHandingToEachOtherStopAfterThreeHandOversAndTheLeadGoesToARep() {
        UUID a = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key, fallback_policy) "
                + "VALUES (?, 'Flow A', 'ACTIVE', 'MANUAL', 'start', CAST('{}' AS jsonb)) RETURNING id", UUID.class, TENANT);
        UUID b = relayFlow("Flow B", a);
        node(a, "start", "start", "{\"next\":\"pass\"}");
        node(a, "pass", "start_flow", "{\"flow\":\"" + b + "\"}");
        handOverFlow(a, "ACTIVE");
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "buy", NOW));

        // Hand-over test → A → B → A, then the fourth is refused: the last run is routed with its reason
        assertThat(runStatuses()).hasSize(4);
        assertThat(jdbc.queryForList("SELECT end_reason FROM " + SCHEMA + ".flow_run WHERE contact_id = ? AND status = 'ROUTED'", String.class, contact))
                .containsExactly("too_many_hand_overs");
        assertThat(owner()).isNotNull();
    }

    @Test
    void anActiveManualFlowNeverAnswersANewLead() {
        saleFlow("ACTIVE");
        assertThat(TenantContext.callAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW))).isFalse();
        assertThat(runStatuses()).isEmpty();
    }

    @Test
    void aQuantityOutsideTheLimitsIsNotSaved() {
        UUID sale = saleFlow("ACTIVE");
        jdbc.update("UPDATE " + SCHEMA + ".flow_node SET config = jsonb_set(config, '{rows,1,value}', '\"10000\"') WHERE flow_id = ? AND node_key = 'ask_qty'", sale);
        handOverFlow(sale, "ACTIVE");
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));
        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "buy", NOW));

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "q2", NOW));

        // 10000 breaks the lead's quantity check: it is left out, the run goes on
        assertThat(jdbc.queryForObject("SELECT quantity FROM " + SCHEMA + ".deals WHERE id = ?", Integer.class, deal)).isNull();
        assertThat(runStatuses()).containsExactlyInAnyOrder("Hand-over test flow:COMPLETED", "Sale test flow:ROUTED");
    }

    @Test
    void aLinkIsSentAsAButtonOrWithAPreviewAndTheFlowGoesOn() {
        when(whatsapp.sendLinkButton(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn("wamid.U1");
        when(whatsapp.sendTextWithPreview(anyString(), anyString(), anyString())).thenReturn("wamid.U2");
        UUID flow = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key, fallback_policy) "
                + "VALUES (?, 'Link flow', 'ACTIVE', 'NEW_LEAD', 'start', CAST(? AS jsonb)) RETURNING id", UUID.class, TENANT,
                "{\"onUnknownReply\":\"ROUTE\",\"maxReprompts\":0,\"timeoutMinutes\":2,\"onExhaust\":\"ROUTE\"}");
        node(flow, "start", "start", "{\"next\":\"map\"}");
        node(flow, "map", "send_link", "{\"text\":\"Hi {{contact.firstName}}, find us here\",\"button_label\":\"Open map\","
                + "\"url\":\"https://maps.example.com/clinic\",\"next\":\"video\"}");
        node(flow, "video", "send_link", "{\"text\":\"Watch our tour\",\"style\":\"preview\",\"url\":\"https://video.example.com/tour\",\"next\":\"to_rep\"}");
        node(flow, "to_rep", "route", "{}");
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET name = 'Asha Verma' WHERE id = ?", contact);

        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        verify(whatsapp).sendLinkButton(anyString(), anyString(), eq("Hi Asha, find us here"), eq("Open map"), eq("https://maps.example.com/clinic"));
        verify(whatsapp).sendTextWithPreview(anyString(), anyString(), eq("Watch our tour\nhttps://video.example.com/tour"));
        assertThat(status()).isEqualTo("ROUTED");
        assertThat(owner()).isNotNull();
    }
}
