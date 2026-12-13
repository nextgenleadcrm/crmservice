package com.kvs.crm.campaign;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.campaign.service.BroadcastUploadService;
import com.kvs.crm.campaign.service.BroadcastUploadService.Adjustment;
import com.kvs.crm.campaign.service.BroadcastUploadService.UploadInput;
import com.kvs.crm.campaign.upload.UploadReader;
import com.kvs.crm.campaign.upload.UploadRow;
import com.kvs.crm.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * Uploaded lists, phase 2 (docs/plans/26-broadcast-upload.md): reading and storing rows, the states each row shows, the
 * consent confirmation, re-deriving after a column change, who may use it, removal, and the 24-hour purge.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class BroadcastUploadIT {

    static final String WABA = "200000000000001";
    static final String NUMBER = "1472233762638906";
    static final String TEMPLATE_MARKETING = "it_upload_marketing";
    static final String TEMPLATE_UTILITY = "it_upload_utility";

    @Autowired BroadcastUploadService uploads;
    @Autowired JdbcTemplate jdbc;

    private final UserRef admin = new UserRef(MANAGER, "ADMIN");
    private final UserRef manager = new UserRef(MANAGER, "MANAGER");
    private final UserRef rep = new UserRef(RAVI, "REP");
    private final Instant now = TestClockConfig.MONDAY_11_IST;

    /** A file with a known contact, an opted-out one, one without consent, one new number, a bad row and a repeat */
    private static final String MIXED = "Name,Mobile\n"
            + "Known,9876543210\n"
            + "Opted,9876543211\n"
            + "NoConsent,9876543212\n"
            + "Unknown,9876543214\n"
            + "Bad,12345\n"
            + "Again,9876543210\n";

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template WHERE name LIKE 'it_upload_%'");
        UUID known = contact(jdbc, "+919876543210", "en");
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET consent_at = now() WHERE id = ?", known);
        UUID opted = contact(jdbc, "+919876543211", "en");
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET consent_at = now(), opted_out_at = now() WHERE id = ?", opted);
        contact(jdbc, "+919876543212", "en");
    }

    // ---- What each row shows ----

    @Test
    void eachRowShowsTheStateOfItsNumber() {
        Map<String, Object> view = upload(admin, "list.csv", MIXED, null, null, null);

        assertThat(counts(view)).containsEntry("ready", 1)
                .containsEntry("needsConsent", 2)
                .containsEntry("optedOut", 1)
                .containsEntry("invalid", 1)
                .containsEntry("duplicate", 1)
                .containsEntry("recentlySent", 0)
                .containsEntry("total", 6)
                .containsEntry("newNumbers", 2);
        assertThat(view.get("consentConfirmed")).isEqualTo(false);
        assertThat(view.get("phoneColumn")).isEqualTo(1);
        assertThat(view.get("nameColumn")).isEqualTo(0);
        assertThat(view.get("fileName")).isEqualTo("list.csv");
    }

    @Test
    void aNumberSentToRecentlyOnlyCountsForAMarketingTemplate() {
        UUID marketing = template(TEMPLATE_MARKETING, "MARKETING");
        UUID utility = template(TEMPLATE_UTILITY, "UTILITY");
        UUID known = contactId("+919876543210");
        sentTo(marketing, known);

        Map<String, Object> upload = upload(admin, "list.csv", "Mobile\n9876543210\n", null, null, null);
        UUID id = (UUID) upload.get("id");

        assertThat(counts(as(() -> uploads.view(admin, id, true)))).containsEntry("recentlySent", 1).containsEntry("ready", 0);
        assertThat(counts(as(() -> uploads.view(admin, id, false)))).containsEntry("ready", 1).containsEntry("recentlySent", 0);

        // A utility broadcast does not count as a recent send, so the number is ready either way
        jdbc.update("DELETE FROM " + SCHEMA + ".broadcast_recipient");
        sentTo(utility, known);
        assertThat(counts(as(() -> uploads.view(admin, id, true)))).containsEntry("ready", 1).containsEntry("recentlySent", 0);
    }

    @Test
    void anOptedOutNumberStaysOptedOutAfterConsentIsConfirmed() {
        Map<String, Object> upload = upload(admin, "list.csv", MIXED, null, null, null);
        UUID id = (UUID) upload.get("id");

        Map<String, Object> confirmed = as(() -> uploads.confirmConsent(admin, id, "Camp form, 8 Dec", true));

        assertThat(counts(confirmed)).containsEntry("ready", 3)
                .containsEntry("needsConsent", 0)
                .containsEntry("optedOut", 1)
                .containsEntry("newNumbers", 2);
        assertThat(confirmed.get("consentConfirmed")).isEqualTo(true);
        assertThat(confirmed.get("consentSource")).isEqualTo("Camp form, 8 Dec");
    }

    @Test
    void withdrawingConsentPutsTheNewNumbersBackToNeedsConsent() {
        UUID id = (UUID) upload(admin, "list.csv", MIXED, null, null, null).get("id");
        as(() -> uploads.confirmConsent(admin, id, "Camp form", true));

        Map<String, Object> back = as(() -> uploads.withdrawConsent(admin, id, true));

        assertThat(counts(back)).containsEntry("needsConsent", 2).containsEntry("ready", 1);
        assertThat(back.get("consentConfirmed")).isEqualTo(false);
    }

    @Test
    void consentNeedsAWrittenSource() {
        UUID id = (UUID) upload(admin, "list.csv", MIXED, null, null, null).get("id");

        assertThatThrownBy(() -> as(() -> uploads.confirmConsent(admin, id, "   ", true)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("consent_source_required"));
        assertThatThrownBy(() -> as(() -> uploads.confirmConsent(admin, id, "x".repeat(301), true)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("consent_source_too_long"));
        assertThat(counts(as(() -> uploads.view(admin, id, true)))).containsEntry("needsConsent", 2);
    }

    // ---- Columns ----

    @Test
    void changingTheColumnGivesTheSameRowsAsAFreshReadOfTheFile() {
        String file = "Name,Mobile,Alt\nAsha,12345,9876543210\nRavi,9876543211,9876543212\n";
        UUID id = (UUID) upload(admin, "list.csv", file, null, null, null).get("id");

        Map<String, Object> moved = as(() -> uploads.adjust(admin, id, new Adjustment(2, null, null), true));

        assertThat(moved.get("phoneColumn")).isEqualTo(2);
        assertThat(counts(moved)).containsEntry("invalid", 0).containsEntry("total", 2);
        List<UploadRow> fresh = UploadReader.read(file.getBytes(StandardCharsets.UTF_8), null, 2, null).rows();
        List<?> shown = (List<?>) moved.get("rows");
        assertThat(shown).hasSize(fresh.size());
        for (int i = 0; i < fresh.size(); i++) {
            assertThat(((Map<?, ?>) shown.get(i)).get("phone")).isEqualTo(fresh.get(i).phone());
        }
    }

    @Test
    void theUploaderCanChooseTheNameColumnAfterwards() {
        UUID id = (UUID) upload(admin, "list.csv", MIXED, null, null, null).get("id");

        Map<String, Object> renamed = as(() -> uploads.adjust(admin, id, new Adjustment(null, null, null), true));
        assertThat(renamed.get("nameColumn")).isEqualTo(0);

        Map<String, Object> onPhone = as(() -> uploads.adjust(admin, id, new Adjustment(null, 1, null), true));
        assertThat(onPhone.get("nameColumn")).isEqualTo(1);
    }

    // ---- Rows and CSV ----

    @Test
    void rowsCanBeReadByStateWithTheirReason() {
        UUID id = (UUID) upload(admin, "list.csv", MIXED, null, null, null).get("id");

        Map<String, Object> invalid = as(() -> uploads.rows(admin, id, "invalid", true, 0, 100));
        assertThat(invalid.get("total")).isEqualTo(1);
        Map<?, ?> row = (Map<?, ?>) ((List<?>) invalid.get("rows")).get(0);
        assertThat(row.get("rowNumber")).isEqualTo(6);
        assertThat(row.get("reason")).isEqualTo("NOT_A_PHONE");

        assertThat(as(() -> uploads.rows(admin, id, null, true, 0, 100)).get("total")).isEqualTo(6);
    }

    @Test
    void theCsvDefusesFormulasAndLeavesNumbersWithoutAPlus() {
        String file = "Name,Mobile\nAsha,=1+1\nRavi,+91 12345\nMeena,9876543210\n";
        UUID id = (UUID) upload(admin, "list.csv", file, null, null, null).get("id");

        String csv = as(() -> uploads.csv(admin, id, null, true));

        assertThat(csv).contains("\"'=1+1\"").contains("\"'+91 12345\"").contains("\"919876543210\"");
        assertThat(csv).doesNotContain(",\"+919876543210\"");
    }

    // ---- Refused files ----

    @Test
    void aRefusedFileGivesItsCode() {
        byte[] exe = {'M', 'Z', (byte) 0x90, 0, 3, 0, 0, 0};

        assertThatThrownBy(() -> as(() -> uploads.upload(admin, new UploadInput("tool.csv", exe, MAIN_BRANCH, null, null, null, null), true)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("unsupported_format"));
        assertThatThrownBy(() -> as(() -> uploads.upload(admin, new UploadInput("empty.csv", new byte[0], MAIN_BRANCH, null, null, null, null), true)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("upload_empty"));
        assertThat(count("broadcast_upload")).isZero();
    }

    @Test
    void aBranchMustBeChosen() {
        assertThatThrownBy(() -> as(() -> uploads.upload(admin, new UploadInput("list.csv", MIXED.getBytes(StandardCharsets.UTF_8),
                null, null, null, null, null), true)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("branch_required"));
    }

    // ---- Who may use it ----

    @Test
    void onlyAnAdminMayUseUploadedLists() {
        UUID id = (UUID) upload(admin, "list.csv", MIXED, null, null, null).get("id");
        byte[] bytes = MIXED.getBytes(StandardCharsets.UTF_8);

        for (UserRef who : List.of(rep, manager)) {
            assertForbidden(() -> uploads.upload(who, new UploadInput("list.csv", bytes, MAIN_BRANCH, null, null, null, null), true));
            assertForbidden(() -> uploads.view(who, id, true));
            assertForbidden(() -> uploads.adjust(who, id, new Adjustment(1, null, null), true));
            assertForbidden(() -> uploads.confirmConsent(who, id, "Camp form", true));
            assertForbidden(() -> uploads.withdrawConsent(who, id, true));
            assertForbidden(() -> uploads.rows(who, id, null, true, 0, 10));
            assertForbidden(() -> uploads.csv(who, id, null, true));
            assertForbidden(() -> uploads.delete(who, id));
        }
        assertThat(count("broadcast_upload")).isEqualTo(1);
    }

    // ---- Replacing, removing and keeping ----

    @Test
    void aReplacedUploadIsRemovedWhenTheNewOneIsStored() {
        UUID first = (UUID) upload(admin, "list.csv", MIXED, null, null, null).get("id");

        UUID second = (UUID) upload(admin, "list.csv", MIXED, null, null, first).get("id");

        assertThat(second).isNotEqualTo(first);
        assertThat(count("broadcast_upload")).isEqualTo(1);
        assertThatThrownBy(() -> as(() -> uploads.view(admin, first, true)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("not_found"));
    }

    @Test
    void anUploadAttachedToADraftCannotBeRemoved() {
        UUID id = (UUID) upload(admin, "list.csv", MIXED, null, null, null).get("id");
        UUID draft = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".broadcast (tenant_id, name, phone_number_id, created_by) "
                + "VALUES (?, 'it draft', ?, ?) RETURNING id", UUID.class, TENANT, NUMBER, MANAGER);
        jdbc.update("UPDATE " + SCHEMA + ".broadcast_upload SET broadcast_id = ? WHERE id = ?", draft, id);

        assertThatThrownBy(() -> as(() -> {
            uploads.delete(admin, id);
            return null;
        })).isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("upload_in_use"));
        assertThat(count("broadcast_upload")).isEqualTo(1);
    }

    @Test
    void anUnattachedUploadIsRemovedAfterTwentyFourHours() {
        UUID old = (UUID) upload(admin, "old.csv", MIXED, null, null, null).get("id");
        jdbc.update("UPDATE " + SCHEMA + ".broadcast_upload SET created_at = ? WHERE id = ?",
                Timestamp.from(now.minus(Duration.ofHours(25))), old);
        UUID fresh = (UUID) upload(admin, "new.csv", MIXED, null, null, null).get("id");

        int purged = as(() -> uploads.purgeUnattached(now));

        assertThat(purged).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".broadcast_upload WHERE id = ?", Integer.class, fresh))
                .isEqualTo(1);
    }

    @Test
    void aUserCanRemoveAnUnattachedUpload() {
        UUID id = (UUID) upload(admin, "list.csv", MIXED, null, null, null).get("id");

        as(() -> {
            uploads.delete(admin, id);
            return null;
        });

        assertThat(count("broadcast_upload")).isZero();
        assertThat(count("broadcast_upload_row")).isZero();
    }

    // ---- Helpers ----

    private Map<String, Object> upload(UserRef who, String name, String file, Integer phone, Integer nameCol, UUID replaces) {
        return as(() -> uploads.upload(who, new UploadInput(name, file.getBytes(StandardCharsets.UTF_8), MAIN_BRANCH, null,
                phone, nameCol, replaces), true));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> counts(Map<String, Object> view) {
        return (Map<String, Object>) view.get("counts");
    }

    private void assertForbidden(Runnable call) {
        assertThatThrownBy(() -> as(() -> {
            call.run();
            return null;
        })).isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.FORBIDDEN));
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + "." + table, Integer.class);
    }

    private UUID contactId(String phone) {
        return jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".contacts WHERE phone = ?", UUID.class, phone);
    }

    private UUID template(String name, String category) {
        return jdbc.queryForObject("INSERT INTO " + SCHEMA + ".whatsapp_template (tenant_id, waba_id, name, language, category, body, "
                + "variables, status, enabled) VALUES (?, ?, ?, 'en', ?, 'Hi {{1}}', '[]'::jsonb, 'APPROVED', true) RETURNING id",
                UUID.class, TENANT, WABA, name, category);
    }

    /** A sent broadcast to the contact, an hour ago */
    private void sentTo(UUID template, UUID contact) {
        UUID broadcast = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".broadcast (tenant_id, name, template_id, phone_number_id, "
                + "status, created_by, created_at, updated_at) VALUES (?, 'it earlier', ?, ?, 'sent', ?, ?, ?) RETURNING id",
                UUID.class, TENANT, template, NUMBER, MANAGER, Timestamp.from(now.minus(Duration.ofHours(1))),
                Timestamp.from(now.minus(Duration.ofHours(1))));
        jdbc.update("INSERT INTO " + SCHEMA + ".broadcast_recipient (tenant_id, broadcast_id, contact_id, phone, status, created_at) "
                + "VALUES (?, ?, ?, '+919876543210', 'sent', ?)", TENANT, broadcast, contact,
                Timestamp.from(now.minus(Duration.ofHours(1))));
    }

    private static <T> T as(Supplier<T> call) {
        return TenantContext.callAs(TENANT, call);
    }
}
