package com.kvs.crm.campaign;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.campaign.service.AudienceQuery.Audience;
import com.kvs.crm.campaign.service.BroadcastService;
import com.kvs.crm.campaign.service.BroadcastService.BroadcastRequest;
import com.kvs.crm.campaign.service.BroadcastUploadService;
import com.kvs.crm.campaign.service.BroadcastUploadService.UploadInput;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

/**
 * Sending to an uploaded list (docs/plans/26-broadcast-upload.md, phase 3): the rows that get the message, the contacts
 * and conversations the send makes, the re-check at send time, the size limit, scheduling, and removal of a draft's list.
 * The send limit is 3 for this class, so the too-many case is small.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
@TestPropertySource(properties = "crm.broadcast.max-recipients=3")
class BroadcastUploadSendIT {

    static final String WABA = "200000000000002";
    static final String NUMBER = "1472233762639001";
    static final String CONSENT_SOURCE = "Camp form, 8 Dec";

    @Autowired BroadcastService broadcasts;
    @Autowired BroadcastUploadService uploads;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    private final UserRef admin = new UserRef(MANAGER, "ADMIN");
    private final Instant now = TestClockConfig.MONDAY_11_IST;
    private UUID marketing;
    private UUID utility;

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template WHERE name LIKE 'it_up_send_%'");
        tenantNumber(jdbc, NUMBER, true);
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_config SET waba_id = ? WHERE phone_number_id = ?", WABA, NUMBER);
        marketing = template("it_up_send_marketing", "MARKETING");
        utility = template("it_up_send_utility", "UTILITY");
    }

    // ---- Who gets it ----

    @Test
    void aKnownConsentedContactGetsTheMessageAndKeepsItsConsent() {
        UUID known = consentedContact("+919876543210");
        UUID list = upload("Mobile\n9876543210\n");

        UUID broadcast = sendFrom(list, marketing);

        assertThat(recipientContacts(broadcast)).containsExactly(known);
        assertThat(consentSource(known)).isNull();
        assertThat(conversationAt(known, MAIN_BRANCH)).isEqualTo(1);
    }

    @Test
    void aNewNumberWithTheUploadersConsentIsCreatedWithItAndSentTo() {
        UUID list = upload("Name,Mobile\nAsha Verma,9876543214\n");
        as(() -> uploads.confirmConsent(admin, list, CONSENT_SOURCE, true));

        UUID broadcast = sendFrom(list, marketing);

        UUID contact = contactByDigits("919876543214");
        assertThat(recipientContacts(broadcast)).containsExactly(contact);
        assertThat(jdbc.queryForObject("SELECT name FROM " + SCHEMA + ".contacts WHERE id = ?", String.class, contact)).isEqualTo("Asha Verma");
        assertThat(jdbc.queryForObject("SELECT consent_source FROM " + SCHEMA + ".contacts WHERE id = ?", String.class, contact))
                .isEqualTo(CONSENT_SOURCE);
        assertThat(jdbc.queryForObject("SELECT consent_at IS NOT NULL FROM " + SCHEMA + ".contacts WHERE id = ?", Boolean.class, contact))
                .isTrue();
        assertThat(conversationAt(contact, MAIN_BRANCH)).isEqualTo(1);
    }

    @Test
    void aNewNumberWithoutConfirmationIsLeftOutAndTheRestStillGoes() {
        UUID known = consentedContact("+919876543210");
        UUID list = upload("Mobile\n9876543210\n9876543214\n");

        UUID broadcast = sendFrom(list, marketing);

        assertThat(recipientContacts(broadcast)).containsExactly(known);
        assertThat(contactByDigitsOrNull("919876543214")).isNull();
    }

    @Test
    void aKnownContactWithNoConsentIsStampedWhenTheUploaderConfirms() {
        UUID existing = contact(jdbc, "+919876543216", "en");
        UUID list = upload("Mobile\n9876543216\n");
        as(() -> uploads.confirmConsent(admin, list, CONSENT_SOURCE, true));

        UUID broadcast = sendFrom(list, marketing);

        assertThat(recipientContacts(broadcast)).containsExactly(existing);
        assertThat(consentSource(existing)).isEqualTo(CONSENT_SOURCE);
    }

    @Test
    void aNumberThatOptedOutAfterTheUploadIsLeftOutAtSend() {
        UUID kept = consentedContact("+919876543210");
        UUID stopped = consentedContact("+919876543211");
        UUID list = upload("Mobile\n9876543210\n9876543211\n");
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET opted_out_at = now() WHERE id = ?", stopped);

        UUID broadcast = sendFrom(list, marketing);

        assertThat(recipientContacts(broadcast)).containsExactly(kept);
    }

    @Test
    void aListWhereEveryoneOptedOutSendsNothingAndKeepsTheDraft() {
        consentedContact("+919876543211");
        UUID list = upload("Mobile\n9876543211\n");
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET opted_out_at = now() WHERE phone_normalized = '919876543211'");
        UUID draft = draft(marketing, list);

        assertThatThrownBy(() -> as(() -> broadcasts.send(admin, draft)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("empty_audience"));
        assertThat(status(draft)).isEqualTo("draft");
        assertThat(count("broadcast_recipient")).isZero();
    }

    @Test
    void theSevenDayCapAppliesToMarketingButNotUtility() {
        UUID known = consentedContact("+919876543210");
        UUID earlier = broadcastSentDaysAgo(3, marketing, known);
        assertThat(earlier).isNotNull();

        UUID marketingList = upload("Mobile\n9876543210\n");
        UUID utilityList = upload("Mobile\n9876543210\n");

        assertThat(count(preview(marketingList, true), "recentlySent")).isEqualTo(1);
        assertThat(previewCount(marketingList, true)).isZero();
        assertThat(previewCount(utilityList, false)).isEqualTo(1);

        UUID broadcast = sendFrom(utilityList, utility);
        assertThat(recipientContacts(broadcast)).containsExactly(known);
    }

    @Test
    void aDifferentFormatOfAnExistingNumberUsesThatContact() {
        UUID existing = consentedContact("+919876543210");
        UUID list = upload("Mobile\n+91 98765 43210\n");

        UUID broadcast = sendFrom(list, marketing);

        assertThat(recipientContacts(broadcast)).containsExactly(existing);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".contacts WHERE phone_normalized = '919876543210'", Integer.class))
                .isEqualTo(1);
    }

    // ---- The size limit and scheduling ----

    @Test
    void tooManyRecipientsCreatesNoContactsAndKeepsTheDraft() {
        UUID list = upload("Name,Mobile\nA,9876543220\nB,9876543221\nC,9876543222\nD,9876543223\n");
        as(() -> uploads.confirmConsent(admin, list, CONSENT_SOURCE, true));
        int contactsBefore = count("contacts");
        UUID draft = draft(marketing, list);

        assertThatThrownBy(() -> as(() -> broadcasts.send(admin, draft)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("too_many_recipients"));
        assertThat(count("contacts")).isEqualTo(contactsBefore);
        assertThat(status(draft)).isEqualTo("draft");
    }

    @Test
    void aScheduledListCreatesNothingUntilItStarts() {
        UUID list = upload("Name,Mobile\nAsha,9876543230\n");
        as(() -> uploads.confirmConsent(admin, list, CONSENT_SOURCE, true));
        UUID draft = draft(marketing, list);
        int contactsBefore = count("contacts");

        Instant at = now.plus(Duration.ofHours(2));
        as(() -> broadcasts.schedule(admin, draft, at));
        assertThat(count("contacts")).isEqualTo(contactsBefore);
        assertThat(count("broadcast_recipient")).isZero();

        as(() -> {
            broadcasts.startScheduled(draft, at);
            return null;
        });
        assertThat(count("contacts")).isEqualTo(contactsBefore + 1);
        assertThat(count("broadcast_recipient")).isEqualTo(1);
    }

    // ---- Preview and the frozen recipients ----

    @Test
    void thePreviewCountIsWhatTheSendFreezes() {
        consentedContact("+919876543210");
        consentedContact("+919876543211");
        UUID list = upload("Name,Mobile\nA,9876543210\nB,9876543211\nC,9876543214\nD,12345\n");

        assertThat(previewCount(list, true)).isEqualTo(2);
        UUID broadcast = sendFrom(list, marketing);

        assertThat(recipientContacts(broadcast)).hasSize(2);
    }

    // ---- The list belongs to one draft; removing the draft removes it ----

    @Test
    void aListHeldByOneDraftCannotGoToAnother() {
        UUID list = upload("Mobile\n9876543210\n");
        draft(marketing, list);

        assertThatThrownBy(() -> draft(marketing, list))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("upload_in_use"));
    }

    @Test
    void deletingADraftRemovesItsListAndRows() {
        UUID list = upload("Mobile\n9876543210\n9876543211\n");
        UUID draft = draft(marketing, list);

        as(() -> {
            broadcasts.delete(admin, draft);
            return null;
        });

        assertThat(count("broadcast_upload")).isZero();
        assertThat(count("broadcast_upload_row")).isZero();
    }

    @Test
    void aDraftCanGoBackToFiltersAndReleasesItsList() {
        UUID list = upload("Mobile\n9876543210\n");
        UUID draft = draft(marketing, list);

        as(() -> broadcasts.update(admin, draft, new BroadcastRequest("Camp", marketing, NUMBER, Audience.any(), null)));

        assertThat(jdbc.queryForObject("SELECT audience_kind FROM " + SCHEMA + ".broadcast WHERE id = ?", String.class, draft))
                .isEqualTo("filters");
        assertThat(jdbc.queryForObject("SELECT broadcast_id IS NULL FROM " + SCHEMA + ".broadcast_upload WHERE id = ?", Boolean.class, list))
                .isTrue();
    }

    @Test
    void uploadsWaitWhileABroadcastIsSending() {
        UUID list = upload("Mobile\n9876543210\n");
        consentedContact("+919876543210");
        sendFrom(list, marketing);

        assertThatThrownBy(() -> upload("Mobile\n9876543211\n"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("broadcast_sending"));
    }

    @Test
    void theListIdReadsFromTheRequestBody() throws Exception {
        UUID list = UUID.randomUUID();
        String body = "{\"name\":\"Camp\",\"templateId\":\"" + marketing + "\",\"phoneNumberId\":\"" + NUMBER
                + "\",\"uploadId\":\"" + list + "\"}";

        BroadcastRequest request = json.readValue(body, BroadcastRequest.class);

        assertThat(request.uploadId()).isEqualTo(list);
        assertThat(request.audience()).isNull();
    }

    // ---- File columns as variables (phase 5) ----

    @Test
    void aFileColumnFillsItsVariableAndABlankCellGetsTheDefault() {
        consentedContact("+919876543210");
        consentedContact("+919123456780");
        UUID list = upload("Name,Mobile,Camp date\nAsha,9876543210,12 Dec\nRavi,9123456780,\n");
        UUID template = twoVariables("it_up_send_camp", "UTILITY", "PRODUCT");
        UUID draft = (UUID) as(() -> broadcasts.create(admin, new BroadcastRequest("Camp", template, NUMBER, null, list,
                Map.of("2", 2)))).get("id");

        as(() -> broadcasts.send(admin, draft));

        List<String> camp = jdbc.queryForList("SELECT params->>1 FROM " + SCHEMA + ".broadcast_recipient WHERE broadcast_id = ?",
                String.class, draft);
        assertThat(camp).containsExactlyInAnyOrder("12 Dec", "our services");
    }

    @Test
    void thePreviewCountsTheRowsWithABlankFileValue() {
        // Consented, so both rows get the message and the blank cell counts among them
        consentedContact("+919876543210");
        consentedContact("+919123456780");
        UUID list = upload("Name,Mobile,Camp date\nAsha,9876543210,12 Dec\nRavi,9123456780,\n");
        UUID template = twoVariables("it_up_send_preview", "UTILITY", "PRODUCT");

        Map<String, Object> preview = as(() -> broadcasts.preview(admin,
                new BroadcastRequest("Camp", template, NUMBER, null, list, Map.of("2", 2))));

        List<?> fileVariables = (List<?>) preview.get("fileVariables");
        assertThat(fileVariables).hasSize(1);
        Map<?, ?> row = (Map<?, ?>) fileVariables.get(0);
        assertThat(row.get("variable")).isEqualTo(2);
        assertThat(row.get("column")).isEqualTo("Camp date");
        assertThat(row.get("blank")).isEqualTo(1L);
    }

    @Test
    void aVariableShowingAnAppointmentCannotComeFromTheFile() {
        UUID list = upload("Name,Mobile,Camp date\nAsha,9876543210,12 Dec\n");
        UUID template = twoVariables("it_up_send_appt", "UTILITY", "APPOINTMENT_DATETIME");

        assertRefused("file_variable_appointment", () -> as(() -> broadcasts.create(admin,
                new BroadcastRequest("Camp", template, NUMBER, null, list, Map.of("2", 2)))));
    }

    @Test
    void aColumnTheFileDoesNotHaveIsRefused() {
        UUID list = upload("Name,Mobile,Camp date\nAsha,9876543210,12 Dec\n");
        UUID template = twoVariables("it_up_send_column", "UTILITY", "PRODUCT");

        assertRefused("file_column_unknown", () -> as(() -> broadcasts.create(admin,
                new BroadcastRequest("Camp", template, NUMBER, null, list, Map.of("2", 9)))));
    }

    @Test
    void aVariableThatTheTemplateDoesNotHaveIsRefused() {
        UUID list = upload("Name,Mobile,Camp date\nAsha,9876543210,12 Dec\n");
        UUID template = twoVariables("it_up_send_unknown", "UTILITY", "PRODUCT");

        assertRefused("file_variable_unknown", () -> as(() -> broadcasts.create(admin,
                new BroadcastRequest("Camp", template, NUMBER, null, list, Map.of("7", 2)))));
    }

    @Test
    void aFileVariableNeedsAListFromAFile() {
        UUID template = twoVariables("it_up_send_filters", "UTILITY", "PRODUCT");

        assertRefused("file_variables_need_upload", () -> as(() -> broadcasts.create(admin,
                new BroadcastRequest("Camp", template, NUMBER, Audience.any(), null, Map.of("2", 2)))));
    }

    @Test
    void theMappingIsSavedWithTheDraftAndReadBack() {
        UUID list = upload("Name,Mobile,Camp date\nAsha,9876543210,12 Dec\n");
        UUID template = twoVariables("it_up_send_saved", "UTILITY", "PRODUCT");
        UUID draft = (UUID) as(() -> broadcasts.create(admin, new BroadcastRequest("Camp", template, NUMBER, null, list,
                Map.of("2", 2)))).get("id");

        Map<String, Object> view = as(() -> broadcasts.get(admin, draft));

        assertThat(view.get("fileVariables")).isEqualTo(Map.of("2", 2));
    }

    private void assertRefused(String code, Runnable call) {
        assertThatThrownBy(call::run)
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    /** A template with {{1}} (the first name) and {{2}} from the given source, approved and complete */
    private UUID twoVariables(String name, String category, String secondSource) {
        return jdbc.queryForObject("INSERT INTO " + SCHEMA + ".whatsapp_template (tenant_id, waba_id, name, language, category, body, "
                + "variables, status, enabled) VALUES (?, ?, ?, 'en', ?, 'Hi {{1}}, camp on {{2}}', CAST(? AS jsonb), 'APPROVED', true) RETURNING id",
                UUID.class, TENANT, WABA, name, category,
                "[{\"index\":1,\"source\":\"CUSTOMER_FIRST_NAME\",\"example\":\"Ravi\"},"
                        + "{\"index\":2,\"source\":\"" + secondSource + "\",\"example\":\"12 Dec\"}]");
    }

    // ---- Helpers ----

    /** A draft on this list with the template, sent now; returns the broadcast id */
    private UUID sendFrom(UUID list, UUID template) {
        UUID draft = draft(template, list);
        as(() -> broadcasts.send(admin, draft));
        return draft;
    }

    private UUID draft(UUID template, UUID list) {
        return (UUID) as(() -> broadcasts.create(admin, new BroadcastRequest("Camp", template, NUMBER, null, list))).get("id");
    }

    private UUID upload(String csv) {
        Map<String, Object> view = as(() -> uploads.upload(admin,
                new UploadInput("list.csv", csv.getBytes(StandardCharsets.UTF_8), MAIN_BRANCH, null, null, null, null), true));
        return (UUID) view.get("id");
    }

    private Map<String, Object> preview(UUID list, boolean marketingTemplate) {
        return as(() -> broadcasts.preview(admin, new BroadcastRequest("Camp", marketingTemplate ? marketing : utility, NUMBER, null, list)));
    }

    private int previewCount(UUID list, boolean marketingTemplate) {
        return (Integer) preview(list, marketingTemplate).get("count");
    }

    private int count(Map<String, Object> preview, String leftOutKey) {
        return (Integer) ((Map<?, ?>) preview.get("leftOut")).get(leftOutKey);
    }

    private UUID consentedContact(String phone) {
        UUID id = contact(jdbc, phone, "en");
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET consent_at = now() WHERE id = ?", id);
        return id;
    }

    private UUID template(String name, String category) {
        // The body has {{1}}, so the template is complete only with one variable mapped to it
        return jdbc.queryForObject("INSERT INTO " + SCHEMA + ".whatsapp_template (tenant_id, waba_id, name, language, category, body, "
                + "variables, status, enabled) VALUES (?, ?, ?, 'en', ?, 'Hi {{1}}', CAST(? AS jsonb), 'APPROVED', true) RETURNING id",
                UUID.class, TENANT, WABA, name, category,
                "[{\"index\":1,\"source\":\"CUSTOMER_FIRST_NAME\",\"example\":\"Ravi\"}]");
    }

    /** A broadcast that went out to the contact {@code days} days ago, with one recipient row */
    private UUID broadcastSentDaysAgo(int days, UUID template, UUID contact) {
        Timestamp at = Timestamp.from(now.minus(Duration.ofDays(days)));
        UUID broadcast = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".broadcast (tenant_id, name, template_id, phone_number_id, "
                + "status, created_by, created_at, updated_at) VALUES (?, 'it earlier', ?, ?, 'sent', ?, ?, ?) RETURNING id",
                UUID.class, TENANT, template, NUMBER, MANAGER, at, at);
        jdbc.update("INSERT INTO " + SCHEMA + ".broadcast_recipient (tenant_id, broadcast_id, contact_id, phone, status, created_at, sent_at) "
                + "VALUES (?, ?, ?, '+919876543210', 'sent', ?, ?)", TENANT, broadcast, contact, at, at);
        return broadcast;
    }

    private List<UUID> recipientContacts(UUID broadcast) {
        return jdbc.queryForList("SELECT contact_id FROM " + SCHEMA + ".broadcast_recipient WHERE broadcast_id = ?", UUID.class, broadcast);
    }

    private String status(UUID broadcast) {
        return jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".broadcast WHERE id = ?", String.class, broadcast);
    }

    private String consentSource(UUID contact) {
        return jdbc.queryForObject("SELECT consent_source FROM " + SCHEMA + ".contacts WHERE id = ?", String.class, contact);
    }

    private int conversationAt(UUID contact, UUID branch) {
        return jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".conversations WHERE contact_id = ? AND branch_id = ?",
                Integer.class, contact, branch);
    }

    private UUID contactByDigits(String digits) {
        return jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".contacts WHERE phone_normalized = ?", UUID.class, digits);
    }

    private UUID contactByDigitsOrNull(String digits) {
        List<UUID> found = jdbc.queryForList("SELECT id FROM " + SCHEMA + ".contacts WHERE phone_normalized = ?", UUID.class, digits);
        return found.isEmpty() ? null : found.get(0);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + "." + table, Integer.class);
    }

    private static <T> T as(Supplier<T> call) {
        return TenantContext.callAs(TENANT, call);
    }
}
