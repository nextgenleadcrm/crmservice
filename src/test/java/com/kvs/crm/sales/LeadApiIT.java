package com.kvs.crm.sales;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.ManualAssignService;
import com.kvs.crm.routing.service.TeamBoard;
import com.kvs.crm.sales.service.LeadQueryService;
import com.kvs.crm.sales.service.LeadStageService;
import com.kvs.crm.sales.service.LeadStageService.Patch;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The lead list, the lead detail, stage and close rules, manual reassignment, and the team board, on the real database */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class LeadApiIT {

    static final java.time.Instant NOW = TestClockConfig.MONDAY_11_IST;

    static final UserRef REP_RAVI = new UserRef(RAVI, "REP");
    static final UserRef REP_MEENA = new UserRef(MEENA, "REP");
    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");

    @Autowired LeadQueryService queries;
    @Autowired LeadStageService stages;
    @Autowired ManualAssignService assigns;
    @Autowired TeamBoard team;
    @Autowired com.kvs.crm.routing.controller.RoutingManagerController routing;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void reset() {
        cleanLeads(jdbc);
    }

    private UUID leadOwnedBy(UUID rep) {
        UUID lead = newLead(jdbc, null, null);
        owns(jdbc, lead, rep);
        return lead;
    }

    private String stageOf(UUID lead) {
        return jdbc.queryForObject("SELECT s.code FROM " + SCHEMA + ".deals d JOIN " + SCHEMA + ".pipeline_stages s ON s.id = d.stage_id "
                + "WHERE d.id = ?", String.class, lead);
    }

    private Patch stage(String code) {
        return new Patch(code, null, null, null, null, null, null, null);
    }

    @Test
    void repSeesOnlyTheirOwnLeadsAndManagerSeesAll() {
        UUID mine = leadOwnedBy(RAVI);
        leadOwnedBy(MEENA);

        var repList = TenantContext.callAs(TENANT, () -> queries.list(REP_RAVI, "mine", null, null, 0, 50, NOW));
        assertThat(repList.items()).hasSize(1);
        assertThat(repList.items().get(0).get("id")).isEqualTo(mine);

        var all = TenantContext.callAs(TENANT, () -> queries.list(MANAGER_USER, "all", null, null, 0, 50, NOW));
        assertThat(all.items()).hasSize(2);
    }

    /** A lead whose conversation last had a message at the given time */
    private UUID leadWithLastMessage(Instant lastMessage) {
        UUID lead = newLead(jdbc, null, null);
        UUID contact = jdbc.queryForObject("SELECT contact_id FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, lead);
        UUID conversation = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, "
                + "last_inbound_at, last_message_at) VALUES (?, ?, ?, ?, ?) RETURNING id", UUID.class, TENANT, contact, MAIN_BRANCH,
                Timestamp.from(lastMessage), Timestamp.from(lastMessage));
        jdbc.update("UPDATE " + SCHEMA + ".deals SET conversation_id = ? WHERE id = ?", conversation, lead);
        return lead;
    }

    @Test
    void theInboxSortedRecentPutsTheNewestMessageFirst() {
        UUID older = leadWithLastMessage(NOW.minus(Duration.ofHours(2)));
        UUID newest = leadWithLastMessage(NOW.minus(Duration.ofMinutes(5)));
        UUID middle = leadWithLastMessage(NOW.minus(Duration.ofMinutes(40)));

        var recent = TenantContext.callAs(TENANT, () -> queries.list(MANAGER_USER, "all", null, null, null, "recent", 0, 50, NOW));

        assertThat(recent.items()).extracting(row -> row.get("id")).containsExactly(newest, middle, older);
    }

    @Test
    void aLeadSaysWhoWroteLast() {
        UUID lead = leadWithLastMessage(NOW.minus(Duration.ofMinutes(5)));
        java.util.function.Supplier<Object> fromUs = () -> TenantContext.callAs(TENANT,
                () -> queries.list(MANAGER_USER, "all", null, null, 0, 50, NOW)).items().get(0).get("lastMessageFromUs");
        java.util.function.BiConsumer<String, Instant> wrote = (sender, at) -> jdbc.update("INSERT INTO " + SCHEMA
                + ".messages (tenant_id, conversation_id, sender_type, content_text, created_at) SELECT ?, conversation_id, ?, 'Hi', ? FROM "
                + SCHEMA + ".deals WHERE id = ?", TENANT, sender, Timestamp.from(at), lead);
        assertThat(fromUs.get()).as("no message").isEqualTo(false);

        Instant first = NOW.minus(Duration.ofMinutes(5));
        wrote.accept("customer", first);
        assertThat(fromUs.get()).as("the customer").isEqualTo(false);
        wrote.accept("bot", first);
        assertThat(fromUs.get()).as("the bot, in the same instant").isEqualTo(true);
        wrote.accept("customer", first.plusSeconds(60));
        assertThat(fromUs.get()).as("the customer again").isEqualTo(false);
        wrote.accept("agent", first.plusSeconds(120));
        assertThat(fromUs.get()).as("a rep").isEqualTo(true);
        assertThat(TenantContext.callAs(TENANT, () -> queries.detail(MANAGER_USER, lead, NOW)).get("lastMessageFromUs")).isEqualTo(true);
    }

    // ---- which business number a lead came in on and replies go from (plan 10, phase 3) ----

    private static final String FRONT_DESK = "1000000000000771";
    private static final String SALES_LINE = "1000000000000772";
    private static final String EXOPHONE = "+918000000771";

    private void removeTestNumbers() {
        jdbc.update("DELETE FROM " + SCHEMA + ".exotel_config WHERE exophone = ?", EXOPHONE);
        jdbc.update("UPDATE " + SCHEMA + ".conversations SET phone_number_id = NULL WHERE phone_number_id IN (?, ?)", FRONT_DESK, SALES_LINE);
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_config WHERE phone_number_id IN (?, ?)", FRONT_DESK, SALES_LINE);
        jdbc.update("DELETE FROM common.channel_number WHERE provider = 'WHATSAPP' AND external_id IN (?, ?)", FRONT_DESK, SALES_LINE);
    }

    @Test
    void aLeadShowsTheLabelOfTheNumberItCameInOnAndTheNumberRepliesGoFrom() {
        removeTestNumbers();
        try {
            tenantNumber(jdbc, FRONT_DESK, false);
            tenantNumber(jdbc, SALES_LINE, false);
            jdbc.update("UPDATE " + SCHEMA + ".whatsapp_config SET label = 'Front desk', display_phone = '+91 80000 00771' WHERE phone_number_id = ?", FRONT_DESK);
            jdbc.update("UPDATE " + SCHEMA + ".whatsapp_config SET label = NULL, display_phone = '+91 80000 00772' WHERE phone_number_id = ?", SALES_LINE);

            UUID lead = leadWithLastMessage(NOW.minus(Duration.ofMinutes(5)));
            owns(jdbc, lead, RAVI);
            jdbc.update("UPDATE " + SCHEMA + ".deals SET entry_number = ? WHERE id = ?", FRONT_DESK, lead);
            jdbc.update("UPDATE " + SCHEMA + ".conversations SET phone_number_id = ? WHERE id = (SELECT conversation_id FROM "
                    + SCHEMA + ".deals WHERE id = ?)", SALES_LINE, lead);

            var row = TenantContext.callAs(TENANT, () -> queries.list(REP_RAVI, "mine", null, null, 0, 50, NOW)).items().get(0);
            assertThat(row.get("entryLabel")).isEqualTo("Front desk");
            assertThat(row.get("entryPhone")).isEqualTo("+91 80000 00771");
            assertThat((Integer) row.get("numberCount")).isGreaterThanOrEqualTo(2);

            // The reply goes from the number the customer last wrote to; without a label, its phone is shown
            var detail = TenantContext.callAs(TENANT, () -> queries.detail(REP_RAVI, lead, NOW));
            assertThat(detail.get("replyNumberLabel")).isEqualTo("+91 80000 00772");
            assertThat((Integer) detail.get("whatsappNumberCount")).isGreaterThanOrEqualTo(2);

            // A call lead shows the ExoPhone's label
            jdbc.update("INSERT INTO " + SCHEMA + ".exotel_config (exophone, label, updated_by) VALUES (?, 'Ward line', ?)", EXOPHONE, MANAGER);
            jdbc.update("UPDATE " + SCHEMA + ".deals SET channel = 'CALL', entry_number = ? WHERE id = ?", EXOPHONE, lead);
            var call = TenantContext.callAs(TENANT, () -> queries.detail(REP_RAVI, lead, NOW));
            assertThat(call.get("entryLabel")).isEqualTo("Ward line");
            assertThat(call.get("entryPhone")).isEqualTo(EXOPHONE);
        } finally {
            cleanLeads(jdbc);
            removeTestNumbers();
        }
    }

    // ---- the Queue by number, sorted by a column and paged on the server (plan 10, phase 4) ----

    private UUID queuedOn(String entryNumber, Instant lastMessage) {
        UUID lead = leadWithLastMessage(lastMessage);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET entry_number = ? WHERE id = ?", entryNumber, lead);
        return lead;
    }

    private LeadQueryService.Page queue(String entryNumber, String sort, String dir, int page, int size) {
        return TenantContext.callAs(TENANT, () -> queries.list(MANAGER_USER,
                new LeadQueryService.ListQuery("queue", null, null, null, entryNumber, sort, dir, page, size), NOW));
    }

    @Test
    void theQueueListsOneNumbersLeadsAndCountsEachNumber() {
        removeTestNumbers();
        try {
            tenantNumber(jdbc, FRONT_DESK, false);
            tenantNumber(jdbc, SALES_LINE, false);
            jdbc.update("UPDATE " + SCHEMA + ".whatsapp_config SET label = 'Front desk', display_phone = '+91 80000 00771' WHERE phone_number_id = ?", FRONT_DESK);
            jdbc.update("UPDATE " + SCHEMA + ".whatsapp_config SET label = '', display_phone = '+91 80000 00772' WHERE phone_number_id = ?", SALES_LINE);
            UUID first = queuedOn(FRONT_DESK, NOW.minus(Duration.ofMinutes(5)));
            UUID second = queuedOn(FRONT_DESK, NOW.minus(Duration.ofMinutes(9)));
            UUID sales = queuedOn(SALES_LINE, NOW.minus(Duration.ofMinutes(7)));
            UUID none = queuedOn(null, NOW.minus(Duration.ofMinutes(3)));
            owns(jdbc, queuedOn(FRONT_DESK, NOW.minus(Duration.ofMinutes(1))), RAVI); // owned: not in the queue

            var frontDesk = queue(FRONT_DESK, "waiting", "asc", 0, 50);
            assertThat(frontDesk.items()).extracting(row -> row.get("id")).containsExactly(first, second);
            assertThat(frontDesk.total()).isEqualTo(2);
            assertThat(queue(SALES_LINE, null, null, 0, 50).items()).extracting(row -> row.get("id")).containsExactly(sales);
            assertThat(queue(LeadQueryService.NO_NUMBER, null, null, 0, 50).items()).extracting(row -> row.get("id")).containsExactly(none);
            assertThat(queue(null, null, null, 0, 50).total()).isEqualTo(4);

            var counts = TenantContext.callAs(TENANT, () -> queries.entryNumbers(MANAGER_USER, "queue", null));
            assertThat(counts).containsExactly(
                    new LeadQueryService.EntryNumberCount(FRONT_DESK, "WHATSAPP", "Front desk", "+91 80000 00771", 2),
                    new LeadQueryService.EntryNumberCount(SALES_LINE, "WHATSAPP", "+91 80000 00772", "+91 80000 00772", 1),
                    new LeadQueryService.EntryNumberCount(null, null, null, null, 1));

            // The counts follow the list's rules: a rep can't read the queue's
            assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> queries.entryNumbers(REP_RAVI, "queue", null)))
                    .isInstanceOf(ApiException.class);
        } finally {
            cleanLeads(jdbc);
            removeTestNumbers();
        }
    }

    @Test
    void theQueueSortsByAColumnWithAPossibleEmergencyOnTopAndPagesWithATotal() {
        UUID oldest = queuedOn(null, NOW.minus(Duration.ofHours(3)));
        UUID middle = queuedOn(null, NOW.minus(Duration.ofMinutes(40)));
        UUID newest = queuedOn(null, NOW.minus(Duration.ofMinutes(5)));
        UUID emergency = queuedOn(null, NOW.minus(Duration.ofHours(1)));
        jdbc.update("UPDATE " + SCHEMA + ".conversations SET ai_handoff_reason = 'emergency' WHERE id = "
                + "(SELECT conversation_id FROM " + SCHEMA + ".deals WHERE id = ?)", emergency);

        assertThat(queue(null, "waiting", "asc", 0, 50).items()).extracting(row -> row.get("id"))
                .containsExactly(emergency, newest, middle, oldest);
        assertThat(queue(null, "waiting", "desc", 0, 50).items()).extracting(row -> row.get("id"))
                .containsExactly(emergency, oldest, middle, newest);

        var page = queue(null, "waiting", "asc", 1, 2);
        assertThat(page.items()).extracting(row -> row.get("id")).containsExactly(middle, oldest);
        assertThat(page.total()).isEqualTo(4);

        jdbc.update("UPDATE " + SCHEMA + ".contacts SET name = 'Zoya' WHERE id = (SELECT contact_id FROM " + SCHEMA + ".deals WHERE id = ?)", newest);
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET name = 'Aman' WHERE id = (SELECT contact_id FROM " + SCHEMA + ".deals WHERE id = ?)", oldest);
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET name = NULL WHERE id = (SELECT contact_id FROM " + SCHEMA + ".deals WHERE id = ?)", middle);
        assertThat(queue(null, "customer", "asc", 0, 50).items()).extracting(row -> row.get("id"))
                .containsExactly(emergency, oldest, newest, middle);

        // An unknown sort keeps the old order, as old apps send none
        assertThat(queue(null, "bogus", null, 0, 50).items()).hasSize(4);
    }

    @Test
    void aLeadWithoutAConversationHasNoReplyNumber() {
        UUID lead = leadOwnedBy(RAVI);
        var detail = TenantContext.callAs(TENANT, () -> queries.detail(REP_RAVI, lead, NOW));
        assertThat(detail.get("replyNumberLabel")).isNull();
        assertThat(detail.get("entryLabel")).isNull();
    }

    @Test
    void aProductLeadKeepsItsQuantitySizeAndDeliveryAddressUntilItCloses() {
        UUID lead = leadOwnedBy(RAVI);

        TenantContext.runAs(TENANT, () -> stages.setOrder(REP_RAVI, lead, 3, "  M ", "  12 MG Road, Pune ", NOW));

        var detail = TenantContext.callAs(TENANT, () -> queries.detail(REP_RAVI, lead, NOW));
        assertThat(detail.get("quantity")).isEqualTo(3);
        assertThat(detail.get("size")).isEqualTo("M");
        assertThat(detail.get("deliveryAddress")).isEqualTo("12 MG Road, Pune");

        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> stages.setOrder(REP_RAVI, lead, 0, null, null, NOW)))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("quantity_range");

        jdbc.update("UPDATE " + SCHEMA + ".deals SET status = 'won' WHERE id = ?", lead);
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> stages.setOrder(REP_RAVI, lead, 1, null, null, NOW)))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("lead_closed");
    }

    @Test
    void theLeadsDeliveryAddressIsSavedToItsContact() {
        UUID lead = leadOwnedBy(RAVI);
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> stages.saveAddressToContact(REP_RAVI, lead, NOW)))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("no_address");

        TenantContext.runAs(TENANT, () -> stages.setOrder(REP_RAVI, lead, 2, "L", "  7 Park Street, Pune ", NOW));
        TenantContext.runAs(TENANT, () -> stages.saveAddressToContact(REP_RAVI, lead, NOW));

        var detail = TenantContext.callAs(TENANT, () -> queries.detail(REP_RAVI, lead, NOW));
        @SuppressWarnings("unchecked")
        var contact = (java.util.Map<String, Object>) detail.get("contact");
        assertThat(contact.get("deliveryAddress")).isEqualTo("7 Park Street, Pune");
        assertThat(detail.get("deliveryAddress")).isEqualTo("7 Park Street, Pune");
    }

    @Test
    void repCannotListAllOrQueueAndCannotOpenAnotherReps_lead() {
        UUID meenas = leadOwnedBy(MEENA);

        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> queries.list(REP_RAVI, "all", null, null, 0, 50, NOW)))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> queries.detail(REP_RAVI, meenas, NOW)))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("not_found");
    }

    @Test
    void newLeadGoesThroughContactedQualifiedFollowUpAndBack() {
        UUID lead = leadOwnedBy(RAVI);
        TenantContext.runAs(TENANT, () -> {
            stages.patch(REP_RAVI, lead, stage("CONTACTED"), NOW);
            stages.patch(REP_RAVI, lead, stage("QUALIFIED"), NOW);
            stages.patch(REP_RAVI, lead, stage("FOLLOW_UP"), NOW);
            stages.patch(REP_RAVI, lead, stage("QUALIFIED"), NOW);
        });
        assertThat(stageOf(lead)).isEqualTo("QUALIFIED");
    }

    @Test
    void skippingAStageIsRefused() {
        UUID lead = leadOwnedBy(RAVI);
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, lead, stage("QUALIFIED"), NOW)))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("bad_transition");
    }

    @Test
    void losingNeedsAKnownReasonAndWonIsFinal() {
        UUID lead = leadOwnedBy(RAVI);
        assertThatThrownBy(() -> TenantContext.runAs(TENANT,
                () -> stages.patch(REP_RAVI, lead, new Patch(null, "lost", null, null, null, null, null, null), NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("lost_reason_required");
        assertThatThrownBy(() -> TenantContext.runAs(TENANT,
                () -> stages.patch(REP_RAVI, lead, new Patch(null, "lost", "BOGUS", null, null, null, null, null), NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("unknown_lost_reason");

        TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, lead, new Patch(null, "won", null, null, null, null, null, null), NOW));
        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".deals WHERE id = ?", String.class, lead)).isEqualTo("won");
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, lead, stage("CONTACTED"), NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("lead_closed");
    }

    @Test
    void lostWithAReasonClosesTheLead() {
        UUID lead = leadOwnedBy(RAVI);
        TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, lead,
                new Patch(null, "lost", "PRICE", null, null, null, null, null), NOW));
        assertThat(jdbc.queryForObject("SELECT lost_reason FROM " + SCHEMA + ".deals WHERE id = ?", String.class, lead)).isEqualTo("PRICE");
        assertThat(jdbc.queryForObject("SELECT closed_at IS NOT NULL FROM " + SCHEMA + ".deals WHERE id = ?", Boolean.class, lead)).isTrue();
    }

    @Test
    void onlyAManagerCanReopenAndItGoesToFollowUp() {
        UUID lead = leadOwnedBy(RAVI);
        TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, lead, new Patch(null, "lost", "OTHER", null, null, null, null, null), NOW));

        assertThatThrownBy(() -> TenantContext.runAs(TENANT,
                () -> stages.patch(REP_RAVI, lead, new Patch(null, "open", null, null, null, null, null, null), NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("managers_only");

        TenantContext.runAs(TENANT, () -> stages.patch(MANAGER_USER, lead, new Patch(null, "open", null, null, null, null, null, null), NOW));
        assertThat(stageOf(lead)).isEqualTo("FOLLOW_UP");
        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".deals WHERE id = ?", String.class, lead)).isEqualTo("open");
    }

    /** The customer came back after the lead closed, so a newer lead is open: one open lead per contact and branch */
    @Test
    void reopeningIsRefusedWhileTheCustomerHasANewerOpenLeadAtTheBranch() {
        UUID old = leadOwnedBy(RAVI);
        TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, old, new Patch(null, "lost", "OTHER", null, null, null, null, null), NOW));
        jdbc.update("INSERT INTO " + SCHEMA + ".deals (tenant_id, pipeline_id, stage_id, contact_id, branch_id, title, channel) "
                + "SELECT tenant_id, pipeline_id, stage_id, contact_id, branch_id, title, channel FROM " + SCHEMA + ".deals WHERE id = ?", old);
        int version = version(old);

        assertThatThrownBy(() -> TenantContext.runAs(TENANT,
                () -> stages.patch(MANAGER_USER, old, new Patch(null, "open", null, null, null, null, null, null), NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("open_lead_exists");
        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".deals WHERE id = ?", String.class, old)).isEqualTo("lost");
        assertThat(version(old)).isEqualTo(version);
    }

    @Test
    void staleVersionIsRefused() {
        UUID lead = leadOwnedBy(RAVI);
        TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, lead, new Patch(null, null, null, null, null, null, "first", null), NOW));

        assertThatThrownBy(() -> TenantContext.runAs(TENANT,
                () -> stages.patch(REP_RAVI, lead, new Patch(null, null, null, null, null, null, "second", 0), NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("version_conflict");
    }

    /** "Mark done" in both apps: the date goes, and nothing else of the lead changes */
    @Test
    void aFollowUpCanBeCleared() {
        UUID lead = leadOwnedBy(RAVI);
        java.time.Instant due = NOW.minusSeconds(3600);
        TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, lead, new Patch("CONTACTED", null, null, null, null, due, "call back", null), NOW));
        assertThat(followUpOf(lead)).isEqualTo(java.sql.Timestamp.from(due));
        // A change that doesn't name it keeps it, as app versions already on phones expect
        TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, lead, new Patch(null, null, null, null, null, null, "called", null), NOW));
        assertThat(followUpOf(lead)).isEqualTo(java.sql.Timestamp.from(due));

        int version = version(lead);
        TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, lead, new Patch(null, null, null, null, null, null, null, version, true), NOW));
        assertThat(followUpOf(lead)).isNull();
        assertThat(stageOf(lead)).isEqualTo("CONTACTED");
        assertThat(version(lead)).isEqualTo(version + 1);
        assertThat(jdbc.queryForMap("SELECT status, notes, assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", lead))
                .containsEntry("status", "open").containsEntry("notes", "called").containsEntry("assigned_to", RAVI);

        // Somebody changed the lead first: refused, as every change is
        assertThatThrownBy(() -> TenantContext.runAs(TENANT,
                () -> stages.patch(REP_RAVI, lead, new Patch(null, null, null, null, null, null, null, version, true), NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("version_conflict");
        assertThatThrownBy(() -> TenantContext.runAs(TENANT,
                () -> stages.patch(REP_RAVI, lead, new Patch(null, null, null, null, null, due, null, null, true), NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("follow_up_both");
    }

    private java.sql.Timestamp followUpOf(UUID lead) {
        return jdbc.queryForObject("SELECT next_follow_up_at FROM " + SCHEMA + ".deals WHERE id = ?", java.sql.Timestamp.class, lead);
    }

    /** PUT /leads/{id}/order with a version answers as PATCH /leads/{id} does; without one, as before */
    @Test
    void anOrderWithAStaleVersionIsRefused() {
        UUID lead = leadOwnedBy(RAVI);
        int version = version(lead);
        TenantContext.runAs(TENANT, () -> stages.setOrder(REP_RAVI, lead, 1, "M", null, version, NOW));

        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> stages.setOrder(REP_RAVI, lead, 2, "L", null, version, NOW)))
                .isInstanceOf(ApiException.class).hasMessage("The lead changed since you opened it. Reload and try again.")
                .extracting("code").isEqualTo("version_conflict");
        assertThat(jdbc.queryForObject("SELECT size FROM " + SCHEMA + ".deals WHERE id = ?", String.class, lead)).isEqualTo("M");

        TenantContext.runAs(TENANT, () -> stages.setOrder(REP_RAVI, lead, 2, "L", null, version + 1, NOW));
        TenantContext.runAs(TENANT, () -> stages.setOrder(REP_RAVI, lead, 3, "XL", null, null, NOW));
        assertThat(version(lead)).isEqualTo(version + 3);

        jdbc.update("UPDATE " + SCHEMA + ".deals SET status = 'won' WHERE id = ?", lead);
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> stages.setOrder(REP_RAVI, lead, 1, null, null, version + 3, NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("lead_closed");
    }

    private int version(UUID lead) {
        return jdbc.queryForObject("SELECT version FROM " + SCHEMA + ".deals WHERE id = ?", Integer.class, lead);
    }

    @Test
    void managerReassignLogsTheReasonAndTheHistoryShowsBothOwners() {
        UUID lead = leadOwnedBy(RAVI);

        // the reason is optional: a blank one is accepted and stored as no note
        TenantContext.runAs(TENANT, () -> assigns.reassign(MANAGER_USER, lead, MEENA, "  ", NOW));
        assertThat(jdbc.queryForObject("SELECT note FROM " + SCHEMA + ".assignment WHERE deal_id = ? ORDER BY created_at DESC LIMIT 1", String.class, lead)).isNull();

        TenantContext.runAs(TENANT, () -> assigns.reassign(MANAGER_USER, lead, MEENA, "Meena speaks Hindi", NOW));

        assertThat(jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, lead)).isEqualTo(MEENA);
        var history = TenantContext.callAs(TENANT, () -> queries.detail(MANAGER_USER, lead, NOW)).get("history");
        assertThat(history.toString()).contains("MANUAL").contains("Meena speaks Hindi");
    }

    @Test
    void aRepHandsOverTheirOwnOpenLeadAndNoOtherOne() {
        UUID lead = leadOwnedBy(RAVI);
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> assigns.reassign(REP_MEENA, lead, MEENA, null, NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("not_found");
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> assigns.reassign(REP_RAVI, lead, RAVI, null, NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("already_owner");

        TenantContext.runAs(TENANT, () -> assigns.reassign(REP_RAVI, lead, MEENA, "Speaks Hindi", NOW));
        assertThat(jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, lead)).isEqualTo(MEENA);
        assertThat(jdbc.queryForMap("SELECT reason, note, from_user_id, created_by FROM " + SCHEMA + ".assignment WHERE deal_id = ? "
                + "ORDER BY created_at DESC LIMIT 1", lead))
                .containsEntry("reason", "MANUAL").containsEntry("note", "Speaks Hindi")
                .containsEntry("from_user_id", RAVI).containsEntry("created_by", RAVI);
        // it is no longer theirs to give
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> assigns.reassign(REP_RAVI, lead, KIRAN, null, NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("not_found");

        // a lead nobody owns, and a closed one
        UUID queued = newLead(jdbc, null, null);
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> assigns.reassign(REP_RAVI, queued, MEENA, null, NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("not_found");
        jdbc.update("UPDATE " + SCHEMA + ".deals SET status = 'won' WHERE id = ?", lead);
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> assigns.reassign(REP_MEENA, lead, RAVI, null, NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("lead_closed");
    }

    @Test
    void aRepSeesWhoCanTakeTheLeadButNotTheTeamBoard() {
        java.security.Principal ravi = () -> jdbc.queryForObject("SELECT email FROM common.users WHERE id = ?", String.class, RAVI);
        var people = (java.util.List<java.util.Map<String, Object>>) TenantContext.callAs(TENANT, () -> routing.assignees(ravi)).getBody();
        assertThat(people).extracting(p -> p.get("userId")).contains(MEENA, MANAGER);
        assertThat(people).allSatisfy(p -> assertThat(p).containsKeys("name", "load").doesNotContainKeys("branches", "oldestUnansweredSince"));
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> routing.team(ravi)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("managers_only");
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> routing.managers(ravi)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("managers_only");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theTeamPageListsTheTenantsManagersAndOnlyAnAdminGetsTheirContact() {
        leadOwnedBy(MANAGER);
        java.security.Principal manager = () -> jdbc.queryForObject("SELECT email FROM common.users WHERE id = ?", String.class, MANAGER);
        java.security.Principal admin = () -> jdbc.queryForObject(
                "SELECT email FROM common.users WHERE role = 'ADMIN' AND active AND tenant_id = ? ORDER BY created_at, id LIMIT 1", String.class, TENANT);

        var seenByManager = (java.util.List<java.util.Map<String, Object>>) TenantContext.callAs(TENANT, () -> routing.managers(manager)).getBody();
        var seenByAdmin = (java.util.List<java.util.Map<String, Object>>) TenantContext.callAs(TENANT, () -> routing.managers(admin)).getBody();

        assertThat(seenByAdmin).extracting(m -> m.get("userId")).contains(MANAGER).doesNotContain(RAVI, MEENA)
                .hasSize(jdbc.queryForObject("SELECT count(*) FROM common.users WHERE role IN ('MANAGER', 'ADMIN') AND active AND tenant_id = ?", Integer.class, TENANT));
        assertThat(seenByAdmin).filteredOn(m -> "ADMIN".equals(m.get("role"))).isNotEmpty();
        assertThat(seenByAdmin).filteredOn(m -> MANAGER.equals(m.get("userId"))).singleElement()
                .satisfies(m -> assertThat(m).containsEntry("activeLeads", 1L).containsEntry("email", manager.getName()).containsKeys("phone", "branches"));
        assertThat(seenByManager).hasSameSizeAs(seenByAdmin).allSatisfy(m -> assertThat(m).doesNotContainKeys("email", "phone"));
    }

    @Test
    void managersCanBeAssignedAndAreListedForTheAssignPicker() {
        UUID lead = leadOwnedBy(RAVI);
        TenantContext.runAs(TENANT, () -> assigns.reassign(MANAGER_USER, lead, MANAGER, "Front desk takes it", NOW));
        assertThat(jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, lead)).isEqualTo(MANAGER);

        var people = TenantContext.callAs(TENANT, () -> team.assignees(NOW));
        assertThat(people.stream().filter(p -> MANAGER.equals(p.get("userId"))).findFirst().orElseThrow().get("role")).isEqualTo("MANAGER");
        assertThat(people.stream().filter(p -> RAVI.equals(p.get("userId"))).findFirst().orElseThrow().get("role")).isEqualTo("REP");
        // the team board itself stays reps only: managers have no capacity to show
        assertThat(TenantContext.callAs(TENANT, () -> team.board(NOW)).stream().map(r -> r.get("userId"))).doesNotContain(MANAGER);
    }

    @Test
    void teamBoardShowsEachRepWithLoadAndShift() {
        load(jdbc, RAVI, 3);
        var board = TenantContext.callAs(TENANT, () -> team.board(NOW));

        assertThat(board).hasSizeGreaterThanOrEqualTo(4);
        var ravi = board.stream().filter(r -> RAVI.equals(r.get("userId"))).findFirst().orElseThrow();
        assertThat(ravi.get("activeLeads")).isEqualTo(3L);
        assertThat(ravi.get("inShift")).isEqualTo(true);
    }
}
