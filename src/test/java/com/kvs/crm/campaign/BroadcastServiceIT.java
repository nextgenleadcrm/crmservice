package com.kvs.crm.campaign;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.campaign.service.AudienceQuery.Audience;
import com.kvs.crm.campaign.service.BroadcastService;
import com.kvs.crm.campaign.service.BroadcastService.BroadcastRequest;
import com.kvs.crm.contact.service.OptOutService;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Broadcasts, Phase 1 (docs/plans/17-broadcasts.md): who may use them, the audience count, drafts, and opt-out. */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class BroadcastServiceIT {

    static final String NUMBER = "1472233762638906";
    static final String WABA = "200000000000001";
    static final String TEMPLATE_NAME = "it_broadcast_camp";

    @Autowired BroadcastService broadcasts;
    @Autowired OptOutService optOut;
    @Autowired JdbcTemplate jdbc;

    private final UserRef manager = new UserRef(MANAGER, "MANAGER");
    private final UserRef admin = new UserRef(MANAGER, "ADMIN");
    private final UserRef rep = new UserRef(RAVI, "REP");
    private final Instant now = TestClockConfig.MONDAY_11_IST;

    private UUID marketing;
    private UUID utility;

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        tenantNumber(jdbc, NUMBER, true);
        // The test number's WABA, so the number and its templates match
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_config SET waba_id = ? WHERE phone_number_id = ?", WABA, NUMBER);
        removeTemplates();
        marketing = template(TEMPLATE_NAME, "MARKETING");
        utility = template(TEMPLATE_NAME + "_u", "UTILITY");
    }

    @AfterEach
    void tearDown() {
        cleanLeads(jdbc);
        removeTemplates();
    }

    @Test
    void aRepCannotPreviewOrListBroadcasts() {
        assertThatThrownBy(() -> as(() -> broadcasts.preview(rep, request(Audience.any()))))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> as(() -> broadcasts.list(rep))).isInstanceOf(ApiException.class);
    }

    @Test
    void thePreviewCountsWhoGetsItAndWhoIsLeftOutAndWhy() {
        UUID ok = contactAt("Ravi Kumar", true, MAIN_BRANCH);
        contactAt("Never Wrote", false, MAIN_BRANCH);
        UUID out = contactAt("Opted Out", true, MAIN_BRANCH);
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET opted_out_at = now() WHERE id = ?", out);
        UUID recent = contactAt("Recently Sent", true, MAIN_BRANCH);
        sentEarlier(recent, marketing, now.minus(Duration.ofDays(2)));
        contact(jdbc, nextPhone(), "en"); // no conversation: not in the audience at all

        Map<String, Object> preview = as(() -> broadcasts.preview(admin, request(Audience.any())));

        assertThat(preview.get("count")).isEqualTo(1);
        assertThat(preview.get("matched")).isEqualTo(4);
        @SuppressWarnings("unchecked")
        Map<String, Object> left = (Map<String, Object>) preview.get("leftOut");
        assertThat(left).containsEntry("noConsent", 1).containsEntry("optedOut", 1).containsEntry("recentlySent", 1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> samples = (List<Map<String, Object>>) preview.get("samples");
        assertThat(samples).extracting(s -> s.get("contactId")).containsExactly(ok);
        assertThat(samples.get(0).get("text")).isEqualTo("Hi Ravi, join our free health camp");
        assertThat((String) samples.get(0).get("phone")).contains("•••");
    }

    @Test
    void theSevenDayCapAppliesToMarketingOnly() {
        UUID recent = contactAt("Recently Sent", true, MAIN_BRANCH);
        sentEarlier(recent, marketing, now.minus(Duration.ofDays(2)));

        Map<String, Object> asMarketing = as(() -> broadcasts.preview(admin, request(Audience.any())));
        Map<String, Object> asUtility = as(() -> broadcasts.preview(admin,
                new BroadcastRequest("Reminder", utility, NUMBER, Audience.any())));

        assertThat(asMarketing.get("count")).isEqualTo(0);
        assertThat(asUtility.get("count")).isEqualTo(1);
    }

    @Test
    void aBroadcastOlderThanSevenDaysDoesNotCount() {
        UUID earlier = contactAt("Sent Long Ago", true, MAIN_BRANCH);
        sentEarlier(earlier, marketing, now.minus(Duration.ofDays(8)));

        assertThat(as(() -> broadcasts.preview(admin, request(Audience.any()))).get("count")).isEqualTo(1);
    }

    @Test
    void filtersNarrowTheAudience() {
        UUID hindi = contactAt("Hindi Lead", true, MAIN_BRANCH);
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET language = 'hi' WHERE id = ?", hindi);
        lead(jdbc, hindi, "product-a");
        UUID english = contactAt("English Won", true, MAIN_BRANCH);
        closedLead(jdbc, english, RAVI);
        contactAt("No Lead", true, MAIN_BRANCH);

        Audience hiOnly = new Audience(List.of(), List.of(), List.of(), List.of(), List.of("hi"), null, null);
        Audience productA = new Audience(List.of(), List.of("product-a"), List.of(), List.of(), List.of(), null, null);
        Audience wonOrNone = new Audience(List.of(), List.of(), List.of("won", "none"), List.of(), List.of(), null, null);
        Audience newStage = new Audience(List.of(), List.of(), List.of(), List.of("NEW"), List.of(), null, null);

        assertThat(as(() -> broadcasts.preview(admin, request(hiOnly))).get("count")).isEqualTo(1);
        assertThat(as(() -> broadcasts.preview(admin, request(productA))).get("count")).isEqualTo(1);
        assertThat(as(() -> broadcasts.preview(admin, request(wonOrNone))).get("count")).isEqualTo(2);
        assertThat(as(() -> broadcasts.preview(admin, request(newStage))).get("count")).isEqualTo(1);
    }

    @Test
    void lastMessageFiltersUseTheConversationTime() {
        UUID active = contactAt("Active", true, MAIN_BRANCH);
        UUID quiet = contactAt("Quiet", true, MAIN_BRANCH);
        jdbc.update("UPDATE " + SCHEMA + ".conversations SET last_message_at = ? WHERE contact_id = ?",
                Timestamp.from(now.minus(Duration.ofDays(1))), active);
        jdbc.update("UPDATE " + SCHEMA + ".conversations SET last_message_at = ? WHERE contact_id = ?",
                Timestamp.from(now.minus(Duration.ofDays(60))), quiet);

        Audience recent = new Audience(List.of(), List.of(), List.of(), List.of(), List.of(), 7, null);
        Audience old = new Audience(List.of(), List.of(), List.of(), List.of(), List.of(), null, 30);

        assertThat(sampleIds(as(() -> broadcasts.preview(admin, request(recent))))).containsExactly(active);
        assertThat(sampleIds(as(() -> broadcasts.preview(admin, request(old))))).containsExactly(quiet);
    }

    @Test
    void aManagerCannotChooseABranchTheyDoNotWorkAt() {
        UUID other = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".branch (tenant_id, code, name) VALUES (?, ?, ?) RETURNING id",
                UUID.class, TENANT, "IT" + System.nanoTime() % 100000, "IT other branch");
        try {
            Audience there = new Audience(List.of(other), List.of(), List.of(), List.of(), List.of(), null, null);
            assertThatThrownBy(() -> as(() -> broadcasts.preview(manager, request(there))))
                    .isInstanceOf(ApiException.class);
        } finally {
            jdbc.update("DELETE FROM " + SCHEMA + ".branch WHERE id = ?", other);
        }
    }

    @Test
    void aDraftIsSavedChangedAndDeleted() {
        Map<String, Object> draft = as(() -> broadcasts.create(manager, request(Audience.any())));
        UUID id = (UUID) draft.get("id");
        assertThat(draft.get("status")).isEqualTo("draft");
        assertThat(draft.get("templateName")).isEqualTo(TEMPLATE_NAME);

        Map<String, Object> changed = as(() -> broadcasts.update(manager, id,
                new BroadcastRequest("Camp, second try", marketing, NUMBER, Audience.any())));
        assertThat(changed.get("name")).isEqualTo("Camp, second try");
        assertThat(as(() -> broadcasts.list(manager))).extracting(m -> m.get("id")).contains(id);

        as(() -> {
            broadcasts.delete(manager, id);
            return null;
        });
        assertThat(as(() -> broadcasts.list(manager))).extracting(m -> m.get("id")).doesNotContain(id);
    }

    @Test
    void aTemplateThatIsNotApprovedIsRefused() {
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_template SET status = 'PENDING' WHERE id = ?", marketing);

        assertThatThrownBy(() -> as(() -> broadcasts.create(manager, request(Audience.any()))))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void stopAndStartChangeTheOptOut() {
        UUID contact = contactAt("Stopper", true, MAIN_BRANCH);

        assertThat(as(() -> optOut.onCustomerText(contact, " STOP! ", now))).isEqualTo(OptOutService.Change.OPTED_OUT);
        assertThat(as(() -> optOut.onCustomerText(contact, "बंद", now))).isEqualTo(OptOutService.Change.NONE);
        assertThat(optedOut(contact)).isTrue();
        assertThat(as(() -> optOut.onCustomerText(contact, "please stop calling me", now))).isEqualTo(OptOutService.Change.NONE);
        assertThat(as(() -> optOut.onCustomerText(contact, "Start", now))).isEqualTo(OptOutService.Change.OPTED_IN);
        assertThat(optedOut(contact)).isFalse();
        assertThat(as(() -> optOut.onCustomerText(contact, "बंद करें", now))).isEqualTo(OptOutService.Change.OPTED_OUT);
    }

    // ---- helpers ----

    private BroadcastRequest request(Audience audience) {
        return new BroadcastRequest("Health camp", marketing, NUMBER, audience);
    }

    private UUID template(String name, String category) {
        return jdbc.queryForObject("INSERT INTO " + SCHEMA + ".whatsapp_template (tenant_id, waba_id, name, language, category, body, "
                        + "variables, status, enabled) VALUES (?, ?, ?, 'en', ?, 'Hi {{1}}, join our free health camp', "
                        + "CAST(? AS jsonb), 'APPROVED', true) RETURNING id", UUID.class, TENANT, WABA, name, category,
                "[{\"index\":1,\"source\":\"CUSTOMER_FIRST_NAME\",\"example\":\"Ravi\"}]");
    }

    private void removeTemplates() {
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template WHERE name LIKE 'it_broadcast_%'");
    }

    private UUID contactAt(String name, boolean consented, UUID branch) {
        UUID id = contact(jdbc, nextPhone(), "en");
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET name = ?, consent_at = " + (consented ? "now()" : "NULL") + " WHERE id = ?", name, id);
        jdbc.update("INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, last_message_at, last_message_text) "
                + "VALUES (?, ?, ?, ?, 'hello')", TENANT, id, branch, Timestamp.from(now.minus(Duration.ofHours(1))));
        return id;
    }

    /** A recipient row of an earlier broadcast, as Phase 2 will write it */
    private void sentEarlier(UUID contact, UUID template, Instant at) {
        UUID b = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".broadcast (tenant_id, name, template_id, phone_number_id, status, created_by) "
                + "VALUES (?, 'Earlier', ?, ?, 'sent', ?) RETURNING id", UUID.class, TENANT, template, NUMBER, MANAGER);
        jdbc.update("INSERT INTO " + SCHEMA + ".broadcast_recipient (tenant_id, broadcast_id, contact_id, phone, status, created_at) "
                + "VALUES (?, ?, ?, '+919900000000', 'delivered', ?)", TENANT, b, contact, Timestamp.from(at));
    }

    private boolean optedOut(UUID contact) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT opted_out_at IS NOT NULL FROM " + SCHEMA + ".contacts WHERE id = ?",
                Boolean.class, contact));
    }

    @SuppressWarnings("unchecked")
    private static List<UUID> sampleIds(Map<String, Object> preview) {
        return ((List<Map<String, Object>>) preview.get("samples")).stream().map(s -> (UUID) s.get("contactId")).toList();
    }

    private static <T> T as(Supplier<T> call) {
        return TenantContext.callAs(TENANT, call);
    }
}
