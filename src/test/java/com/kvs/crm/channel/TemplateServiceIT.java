package com.kvs.crm.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.channel.service.TemplateService.AuthOptions;
import com.kvs.crm.channel.service.TemplateService.TemplateRequest;
import com.kvs.crm.channel.service.TemplateService.PhoneButton;
import com.kvs.crm.channel.service.TemplateService.UrlButton;
import com.kvs.crm.channel.service.TemplateService.Variable;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Template status from Meta, the rules for approval and sending, and the checks on a new template. Meta is not called here. */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class TemplateServiceIT {

    static final String WABA = "200000000000001";

    @Autowired TemplateService templates;
    @Autowired JdbcTemplate jdbc;

    private final ObjectMapper json = new ObjectMapper();
    private final UserRef admin = new UserRef(MANAGER, "ADMIN");

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template");
        com.kvs.crm.routing.RoutingFixtures.tenantNumber(jdbc, "1472233762638906", true);
        // Another test's number may be left as the default: templates belong to the default number's account
        // Cleared first: the default is unique, so setting it row by row could collide with a row another test left as default
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_config SET is_default = false");
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_config SET is_default = (phone_number_id = '1472233762638906')");
    }

    @Test
    void aStatusWebhookMovesTheTemplateByItsMetaId() throws Exception {
        UUID id = insert("order_ready", "PENDING", "100");

        var value = json.readTree("{\"message_template_id\": 100, \"event\": \"APPROVED\"}");
        TENANT_RUN(() -> templates.onWebhook(WABA, value));

        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".whatsapp_template WHERE id = ?", String.class, id))
                .isEqualTo("APPROVED");
    }

    @Test
    void aRejectionKeepsMetasReason() throws Exception {
        UUID id = insert("order_ready", "PENDING", "101");

        var value = json.readTree("{\"message_template_id\": 101, \"event\": \"REJECTED\", \"reason\": \"INVALID_FORMAT\"}");
        TENANT_RUN(() -> templates.onWebhook(WABA, value));

        assertThat(jdbc.queryForObject("SELECT status || ':' || rejected_reason FROM " + SCHEMA + ".whatsapp_template WHERE id = ?",
                String.class, id)).isEqualTo("REJECTED:INVALID_FORMAT");
    }

    @Test
    void aStatusWeDoNotTrackIsIgnored() throws Exception {
        UUID id = insert("order_ready", "PENDING", "102");

        var value = json.readTree("{\"message_template_id\": 102, \"event\": \"FLAGGED\"}");
        TENANT_RUN(() -> templates.onWebhook(WABA, value));

        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".whatsapp_template WHERE id = ?", String.class, id))
                .isEqualTo("PENDING");
    }

    @Test
    void aTemplateThatIsNotApprovedCannotBeShownToReps() {
        UUID pending = insert("order_ready", "PENDING", "103");

        assertThatThrownBy(() -> TENANT_CALL(() -> templates.enable(admin, pending, true)))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aTemplateMustUseEveryVariableItNames() {
        var request = new TemplateRequest("order_ready", "en", null, "Hi {{1}}, your order is ready.", null, List.of(), "UTILITY", List.of(), null);

        assertThatThrownBy(() -> TENANT_CALL(() -> templates.save(admin, null, request)))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aValidTemplateIsSavedAsADraftWithItsVariables() {
        var request = new TemplateRequest("order_ready", "en", null, "Hi {{1}}, your order is ready.", null,
                List.of(new Variable(1, "CUSTOMER_FIRST_NAME", "Asha")), "MARKETING", List.of(), null);

        var saved = TENANT_CALL(() -> templates.save(admin, null, request));

        assertThat(saved.status()).isEqualTo("DRAFT");
        assertThat(saved.category()).isEqualTo("MARKETING");
        assertThat(saved.wabaId()).isEqualTo(WABA);
        assertThat(saved.variables()).extracting(Variable::source).containsExactly("CUSTOMER_FIRST_NAME");
    }

    @Test
    void aPhoneButtonIsSavedAndReadBack() {
        var request = new TemplateRequest("call_clinic", "en", null, "Call us any time.", null, List.of(), "UTILITY",
                List.of(), null, null, null, null, new PhoneButton("Call us", "+91 98765 43210"));

        var saved = TENANT_CALL(() -> templates.save(admin, null, request));

        assertThat(saved.phoneButton()).isEqualTo(new PhoneButton("Call us", "+919876543210"));
        assertThat(saved.urlButton()).isNull();
        var listed = TENANT_CALL(() -> templates.list(admin)).stream().filter(x -> x.id().equals(saved.id())).findFirst();
        assertThat(listed.orElseThrow().phoneButton()).isEqualTo(saved.phoneButton());
    }

    @Test
    void aLinkButtonIsSavedAndReadBack() {
        var request = new TemplateRequest("ai_updates", "en", null, "Read today's update.", null, List.of(), "MARKETING",
                List.of(), null, null, null, new UrlButton("Watch", "https://example.com/a"));

        var saved = TENANT_CALL(() -> templates.save(admin, null, request));

        assertThat(saved.urlButton()).isEqualTo(new UrlButton("Watch", "https://example.com/a"));
        assertThat(saved.buttons()).isEmpty();
        var listed = TENANT_CALL(() -> templates.list(admin)).stream().filter(x -> x.id().equals(saved.id())).findFirst();
        assertThat(listed.orElseThrow().urlButton()).isEqualTo(saved.urlButton());
    }

    @Test
    void aLinkButtonIsRefusedWithReplyButtons() {
        var request = new TemplateRequest("ai_updates", "en", null, "Read today's update.", null, List.of(), "MARKETING",
                List.of("Yes"), null, null, null, new UrlButton("Watch", "https://example.com/a"));

        assertThatThrownBy(() -> TENANT_CALL(() -> templates.save(admin, null, request))).isInstanceOf(ApiException.class);
    }

    @Test
    void anApprovedTemplateFromMetaCanGetItsVariablesAndThenBeShown() {
        UUID id = insert("order_ready", "APPROVED", "104");
        assertThatThrownBy(() -> TENANT_CALL(() -> templates.enable(admin, id, true))).isInstanceOf(ApiException.class);

        TENANT_CALL(() -> templates.setVariables(admin, id, List.of(new Variable(1, "CUSTOMER_FIRST_NAME", "Asha"))));
        var shown = TENANT_CALL(() -> templates.enable(admin, id, true));

        assertThat(shown.enabled()).isTrue();
        assertThat(shown.variables()).extracting(Variable::source).containsExactly("CUSTOMER_FIRST_NAME");
    }

    @Test
    void variablesCannotBeSetOnATemplateThatIsNotApproved() {
        UUID pending = insert("order_ready", "PENDING", "105");

        assertThatThrownBy(() -> TENANT_CALL(() -> templates.setVariables(admin, pending,
                List.of(new Variable(1, "CUSTOMER_FIRST_NAME", "Asha")))))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void variablesMustMatchTheBodyPlaceholders() {
        UUID id = insert("order_ready", "APPROVED", "106");

        assertThatThrownBy(() -> TENANT_CALL(() -> templates.setVariables(admin, id, List.of())))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> TENANT_CALL(() -> templates.setVariables(admin, id,
                List.of(new Variable(2, "PRODUCT", "Ayurveda")))))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void anAppointmentSourceIsAcceptedAndSentOnlyWhenTheLeadHasAnAppointment() {
        UUID id = insert("order_ready", "APPROVED", "107");
        TENANT_CALL(() -> templates.setVariables(admin, id, List.of(new Variable(1, "APPOINTMENT_DATETIME", "5 Dec 2026, 10:30 AM"))));
        var template = TENANT_CALL(() -> templates.list(admin)).stream().filter(t -> t.id().equals(id)).findFirst().orElseThrow();

        assertThat(templates.needsAppointment(template, java.util.Map.of())).isTrue();
        assertThat(templates.needsAppointment(template, java.util.Map.of("APPOINTMENT_DATETIME", "5 Dec 2026, 10:30 AM"))).isFalse();
        assertThat(templates.fill(template, java.util.Map.of("APPOINTMENT_DATETIME", "5 Dec 2026, 10:30 AM")).params())
                .containsExactly("5 Dec 2026, 10:30 AM");
    }

    @Test
    void theAppointmentTimeIsShownInClinicTimeAndTheReferenceIsEightCharacters() {
        assertThat(TemplateService.appointmentDateTime(Instant.parse("2026-12-05T05:00:00Z"))).isEqualTo("5 Dec 2026, 10:30 AM");
        assertThat(TemplateService.appointmentRef(UUID.fromString("3f9a1c2b-0000-4000-8000-000000000000"))).isEqualTo("3F9A1C2B");
    }

    private UUID insert(String name, String status, String metaId) {
        return jdbc.queryForObject(
                "INSERT INTO " + SCHEMA + ".whatsapp_template (tenant_id, waba_id, meta_id, name, language, category, body, variables, status, enabled) "
                        + "VALUES (?, ?, ?, ?, 'en', 'UTILITY', 'Hi {{1}}.', CAST('[]' AS jsonb), ?, false) RETURNING id",
                UUID.class, TENANT, WABA, metaId, name, status);
    }

    // ---- Authentication templates (plan 14) ----

    private static TemplateRequest authRequest(String name, AuthOptions auth) {
        // The header, body, variables and quick replies an admin might send are dropped: Meta writes a code template's words
        return new TemplateRequest(name, "en", "Ignored header", "Ignored body {{1}}", "Ignored footer",
                List.of(new Variable(1, "CUSTOMER_FIRST_NAME", "Asha")), "AUTHENTICATION", List.of("Yes"), true, null, auth);
    }

    @Test
    void anAuthenticationTemplateIsSavedWithMetasWordingAndItsExtras() {
        var saved = TENANT_CALL(() -> templates.save(admin, null,
                authRequest("verify_code", new AuthOptions(true, 10, "copy_code", " Copy code ", null, null))));

        assertThat(saved.category()).isEqualTo("AUTHENTICATION");
        assertThat(saved.status()).isEqualTo("DRAFT");
        assertThat(saved.body()).isEqualTo("{{1}} is your verification code. For your security, do not share this code.");
        assertThat(saved.footerText()).isEqualTo("This code expires in 10 minutes.");
        assertThat(saved.headerText()).isNull();
        assertThat(saved.variables()).isEmpty();
        assertThat(saved.buttons()).isEmpty();
        assertThat(saved.callPermission()).isFalse();
        assertThat(saved.complete()).isTrue();
        assertThat(saved.auth()).isEqualTo(new AuthOptions(true, 10, "COPY_CODE", "Copy code", null, null));
    }

    @Test
    void anAuthenticationTemplateGoesToMetaAsASecurityFlagAnExpiryAndACodeButton() throws Exception {
        var copy = TemplateService.authComponents(new AuthOptions(false, 5, "COPY_CODE", "Copy code", null, null));
        assertThat((Object) json.valueToTree(copy)).isEqualTo(json.readTree("[{\"type\":\"BODY\",\"add_security_recommendation\":false},"
                + "{\"type\":\"FOOTER\",\"code_expiration_minutes\":5},"
                + "{\"type\":\"BUTTONS\",\"buttons\":[{\"type\":\"OTP\",\"otp_type\":\"COPY_CODE\",\"text\":\"Copy code\"}]}]"));

        var oneTap = TemplateService.authComponents(new AuthOptions(true, null, "ONE_TAP", null, "com.example.app", "K8a/AINcGX7"));
        assertThat((Object) json.valueToTree(oneTap)).isEqualTo(json.readTree("[{\"type\":\"BODY\",\"add_security_recommendation\":true},"
                + "{\"type\":\"BUTTONS\",\"buttons\":[{\"type\":\"OTP\",\"otp_type\":\"ONE_TAP\","
                + "\"supported_apps\":[{\"package_name\":\"com.example.app\",\"signature_hash\":\"K8a/AINcGX7\"}]}]}]"));
    }

    @Test
    void anAuthenticationTemplateChecksItsExpiryAndTheAppForOneTap() {
        assertThatThrownBy(() -> TENANT_CALL(() -> templates.save(admin, null,
                authRequest("verify_a", new AuthOptions(true, 91, "COPY_CODE", null, null, null)))))
                .isInstanceOf(ApiException.class).hasMessageContaining("90 minutes");
        assertThatThrownBy(() -> TENANT_CALL(() -> templates.save(admin, null,
                authRequest("verify_b", new AuthOptions(true, null, "ONE_TAP", null, null, null)))))
                .isInstanceOf(ApiException.class).hasMessageContaining("package name");
        assertThatThrownBy(() -> TENANT_CALL(() -> templates.save(admin, null,
                authRequest("verify_c", new AuthOptions(true, null, "ONE_TAP", null, "com.example.app", "short")))))
                .isInstanceOf(ApiException.class).hasMessageContaining("signature hash");
        assertThatThrownBy(() -> TENANT_CALL(() -> templates.save(admin, null,
                authRequest("verify_d", new AuthOptions(true, null, "ZERO_TAP", null, null, null)))))
                .isInstanceOf(ApiException.class).hasMessageContaining("Copy code or One-tap");
    }

    @Test
    void anApprovedAuthenticationTemplateIsNeverOfferedForALead() {
        UUID id = insert("verify_code", "APPROVED", "105");
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_template SET category = 'AUTHENTICATION', enabled = true, "
                + "body = '{{1}} is your verification code.' WHERE id = ?", id);

        assertThat(TENANT_CALL(() -> templates.approvedFor(WABA))).isEmpty();
        assertThat(TENANT_CALL(() -> templates.available(admin))).isEmpty();
        assertThat(TENANT_CALL(() -> templates.sendable(id, WABA))).isEmpty();
        assertThat(TENANT_CALL(() -> templates.approvedNamed(WABA, "verify_code", "en"))).isEmpty();
        assertThatThrownBy(() -> TENANT_CALL(() -> templates.enable(admin, id, true)))
                .isInstanceOf(ApiException.class).hasMessageContaining("never shown to reps");
    }

    @Test
    void anAuthenticationTemplateFromMetaKeepsItsExtras() throws Exception {
        var listed = json.readTree("""
                [{"type":"BODY","text":"*{{1}}* is your verification code. For your security, do not share this code.","add_security_recommendation":true},
                 {"type":"FOOTER","text":"This code expires in 15 minutes."},
                 {"type":"BUTTONS","buttons":[{"type":"URL","text":"Copy code","url":"https://www.whatsapp.com/otp/code/?otp_type=COPY_CODE&code=otp{{1}}"}]}]
                """);
        assertThat(TemplateService.authFromMeta(listed)).isEqualTo(new AuthOptions(true, 15, "COPY_CODE", "Copy code", null, null));

        var oneTap = json.readTree("""
                [{"type":"BODY","text":"{{1}} is your verification code."},
                 {"type":"BUTTONS","buttons":[{"type":"OTP","otp_type":"ONE_TAP","text":"Copy code",
                   "supported_apps":[{"package_name":"com.example.app","signature_hash":"K8a/AINcGX7"}]}]}]
                """);
        assertThat(TemplateService.authFromMeta(oneTap))
                .isEqualTo(new AuthOptions(false, null, "ONE_TAP", "Copy code", "com.example.app", "K8a/AINcGX7"));
    }

    private static <T> T TENANT_CALL(java.util.function.Supplier<T> call) {
        return TenantContext.callAs(TENANT, call);
    }

    private static void TENANT_RUN(Runnable call) {
        TenantContext.runAs(TENANT, call);
    }
}
