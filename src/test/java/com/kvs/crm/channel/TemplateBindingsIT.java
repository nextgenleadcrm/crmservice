package com.kvs.crm.channel;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.TemplateBindings;
import com.kvs.crm.channel.service.TemplateBindings.Binding;
import com.kvs.crm.channel.service.TemplateBindings.Purpose;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static com.kvs.crm.routing.RoutingFixtures.RAVI;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Which template each system message uses (docs/plans/18-second-tenant.md, B4): the default until an admin binds a name, then
 * the tenant's own; only an admin may change it; the card's status follows the tenant's template list. Runs against wacrm_test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class TemplateBindingsIT {

    static final String ADMIN_EMAIL = "admin@test";
    static final String PASSWORD = "Password@123";
    static final String BINDINGS = "/api/v1/channel/templates/bindings";

    @Autowired TemplateBindings bindings;
    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate rest;
    @Autowired AuthService auth;

    UserRef admin;
    UserRef manager;
    UserRef rep;
    List<String> defaultBefore = List.of();

    @BeforeEach
    void startClean() {
        clean();
        admin = new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = ?", UUID.class, ADMIN_EMAIL), "ADMIN");
        manager = new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'manager@test'", UUID.class), "MANAGER");
        rep = new UserRef(RAVI, "REP");
    }

    @AfterEach
    void leaveNothing() {
        clean();
    }

    private void clean() {
        jdbc.update("DELETE FROM acmedata.template_binding");
        jdbc.update("DELETE FROM acmedata.whatsapp_config WHERE phone_number_id = '199000000000001'");
        defaultBefore.forEach(id -> jdbc.update("UPDATE acmedata.whatsapp_config SET is_default = true WHERE phone_number_id = ?", id));
        jdbc.update("DELETE FROM acmedata.whatsapp_template WHERE waba_id = '299000000000001'");
        jdbc.update("DELETE FROM acmedata.whatsapp_template WHERE name LIKE 'binding_test_%'");
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'channel.template_binding'");
    }

    private static <T> T inTenant(Supplier<T> action) {
        return TenantContext.callAs(TENANT, action::get);
    }

    private Binding row(List<Binding> list, Purpose purpose) {
        return list.stream().filter(b -> b.purpose().equals(purpose.name())).findFirst().orElseThrow();
    }

    private static void assertCode(Runnable action, String code) {
        assertThatThrownBy(action::run).isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo(code));
    }

    @Test
    void withNothingBoundTheBookingMessagesHaveNoNameAndTheOthersTheirDefault() {
        for (Purpose booking : List.of(Purpose.BOOKING_CONFIRMATION, Purpose.BOOKING_RESCHEDULED, Purpose.BOOKING_REMINDER,
                Purpose.BOOKING_CANCELLED)) {
            assertThat(inTenant(() -> bindings.name(booking))).isNull();
            Binding row = row(inTenant(() -> bindings.list(manager)), booking);
            assertThat(row.name()).isNull();
            assertThat(row.defaultName()).isNull();
            assertThat(row.status()).isEqualTo("NOT_SET");
        }
        assertThat(inTenant(() -> bindings.name(Purpose.PASSWORD_RECOVERY))).isEqualTo("verify_password_recovery");
        assertThat(inTenant(() -> bindings.name(Purpose.CALL_CONSENT_HI))).isEqualTo("call_consent_hi");
        assertThat(inTenant(() -> bindings.name(Purpose.MISSED_CALL_CALLBACK))).isEqualTo("missed_call_callback");

        List<Binding> list = inTenant(() -> bindings.list(manager));
        assertThat(list).hasSize(Purpose.values().length).noneMatch(Binding::custom);
    }

    @Test
    void anAdminBindsAnotherNameAndAnyMessageUsesItAtOnce() {
        Binding saved = inTenant(() -> bindings.save(admin, "BOOKING_CONFIRMATION", "  clinic_booked  "));

        assertThat(saved.name()).isEqualTo("clinic_booked");
        assertThat(saved.defaultName()).isNull();
        assertThat(saved.custom()).isTrue();
        assertThat(inTenant(() -> bindings.name(Purpose.BOOKING_CONFIRMATION))).isEqualTo("clinic_booked");
        // The other messages are unchanged
        assertThat(inTenant(() -> bindings.name(Purpose.BOOKING_CANCELLED))).isNull();
        assertThat(jdbc.queryForObject("SELECT updated_by FROM acmedata.template_binding WHERE purpose = 'BOOKING_CONFIRMATION'", UUID.class))
                .isEqualTo(admin.id());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.settings_audit WHERE area = 'channel.template_binding' "
                + "AND action = 'saved' AND changed_by = ?", Integer.class, admin.id())).isEqualTo(1);
    }

    @Test
    void aBlankNameOrTheDefaultNamePutsTheDefaultBack() {
        inTenant(() -> bindings.save(admin, "MISSED_CALL_CALLBACK", "binding_test_missed"));
        assertThat(inTenant(() -> bindings.name(Purpose.MISSED_CALL_CALLBACK))).isEqualTo("binding_test_missed");

        Binding blank = inTenant(() -> bindings.save(admin, "MISSED_CALL_CALLBACK", "  "));
        assertThat(blank.custom()).isFalse();
        assertThat(inTenant(() -> bindings.name(Purpose.MISSED_CALL_CALLBACK))).isEqualTo("missed_call_callback");

        inTenant(() -> bindings.save(admin, "MISSED_CALL_CALLBACK", "binding_test_missed"));
        inTenant(() -> bindings.save(admin, "MISSED_CALL_CALLBACK", "missed_call_callback"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.template_binding", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.settings_audit WHERE area = 'channel.template_binding' "
                + "AND action = 'reset'", Integer.class)).isEqualTo(2);
    }

    @Test
    void aBlankNameClearsABookingMessage() {
        inTenant(() -> bindings.save(admin, "BOOKING_CONFIRMATION", "clinic_booked"));
        Binding cleared = inTenant(() -> bindings.save(admin, "BOOKING_CONFIRMATION", ""));
        assertThat(cleared.name()).isNull();
        assertThat(cleared.custom()).isFalse();
        assertThat(cleared.status()).isEqualTo("NOT_SET");
    }

    @Test
    void badInputIsRefusedAndNothingIsSaved() {
        assertCode(() -> inTenant(() -> bindings.save(admin, "BOOKING_CONFIRMATION", "Has Spaces")), "template_name_invalid");
        assertCode(() -> inTenant(() -> bindings.save(admin, "BOOKING_CONFIRMATION", "UPPER")), "template_name_invalid");
        assertCode(() -> inTenant(() -> bindings.save(admin, "BOOKING_CONFIRMATION", "x".repeat(513))), "template_name_invalid");
        assertCode(() -> inTenant(() -> bindings.save(admin, "NO_SUCH_MESSAGE", "ok_name")), "unknown_purpose");
        assertCode(() -> inTenant(() -> bindings.save(admin, null, "ok_name")), "unknown_purpose");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.template_binding", Integer.class)).isZero();
    }

    @Test
    void aManagerReadsButOnlyAnAdminChangesAndARepDoesNeither() {
        assertThat(inTenant(() -> bindings.list(manager))).isNotEmpty();
        assertCode(() -> inTenant(() -> bindings.save(manager, "BOOKING_CONFIRMATION", "clinic_booked")), "admins_only");
        assertThatThrownBy(() -> inTenant(() -> bindings.list(rep))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> inTenant(() -> bindings.save(rep, "BOOKING_CONFIRMATION", "clinic_booked"))).isInstanceOf(ApiException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.template_binding", Integer.class)).isZero();
    }

    @Test
    void theStatusFollowsTheTenantsOwnTemplateList() {
        connectAccount();
        inTenant(() -> bindings.save(admin, "BOOKING_REMINDER", "binding_test_reminder"));
        // Not in the list yet
        assertThat(row(inTenant(() -> bindings.list(manager)), Purpose.BOOKING_REMINDER).status()).isEqualTo("NOT_FOUND");

        jdbc.update("INSERT INTO acmedata.whatsapp_template (tenant_id, waba_id, meta_id, name, language, category, body, status) "
                + "VALUES (?, '299000000000001', 'meta-binding-test-hi', 'binding_test_reminder', 'hi', 'UTILITY', 'नमस्ते', 'PENDING')", TENANT);
        assertThat(row(inTenant(() -> bindings.list(manager)), Purpose.BOOKING_REMINDER).status()).isEqualTo("PENDING");

        jdbc.update("INSERT INTO acmedata.whatsapp_template (tenant_id, waba_id, meta_id, name, language, category, body, status) "
                + "VALUES (?, '299000000000001', 'meta-binding-test-en', 'binding_test_reminder', 'en', 'UTILITY', 'Hello', 'APPROVED')", TENANT);
        assertThat(row(inTenant(() -> bindings.list(manager)), Purpose.BOOKING_REMINDER).status()).isEqualTo("APPROVED");

        // The password recovery code is an authentication template, but the synced list holds it like any other
        jdbc.update("INSERT INTO acmedata.whatsapp_template (tenant_id, waba_id, meta_id, name, language, category, body, status) "
                + "VALUES (?, '299000000000001', 'meta-binding-test-auth', 'verify_password_recovery', 'en', 'UTILITY', '{{1}} is your code', 'APPROVED')", TENANT);
        assertThat(row(inTenant(() -> bindings.list(manager)), Purpose.PASSWORD_RECOVERY).status()).isEqualTo("APPROVED");
    }

    @Test
    void aTemplateOnAnotherAccountIsNotFoundForTheConnectedNumber() {
        connectAccount();
        inTenant(() -> bindings.save(admin, "BOOKING_CONFIRMATION", "binding_test_booked"));
        jdbc.update("INSERT INTO acmedata.whatsapp_template (tenant_id, waba_id, meta_id, name, language, category, body, status) "
                + "VALUES (?, '299000000000002', 'meta-binding-test-old', 'binding_test_booked', 'en', 'UTILITY', 'Hello', 'APPROVED')", TENANT);
        assertThat(row(inTenant(() -> bindings.list(manager)), Purpose.BOOKING_CONFIRMATION).status()).isEqualTo("NOT_FOUND");

        jdbc.update("INSERT INTO acmedata.whatsapp_template (tenant_id, waba_id, name, language, category, body, status) "
                + "VALUES (?, '299000000000001', 'binding_test_booked', 'en', 'UTILITY', 'Hello', 'DRAFT')", TENANT);
        assertThat(row(inTenant(() -> bindings.list(manager)), Purpose.BOOKING_CONFIRMATION).status()).isEqualTo("DRAFT");
    }

    /** Makes a number on account 299000000000001 the default one, until clean() */
    private void connectAccount() {
        defaultBefore = jdbc.queryForList("SELECT phone_number_id FROM acmedata.whatsapp_config WHERE is_default", String.class);
        jdbc.update("UPDATE acmedata.whatsapp_config SET is_default = false WHERE is_default");
        jdbc.update("INSERT INTO acmedata.whatsapp_config (phone_number_id, waba_id, access_token_enc, is_default, updated_by) "
                + "VALUES ('199000000000001', '299000000000001', 'not-a-token', true, ?)", admin.id());
    }

    private HttpEntity<String> request(String email, String json) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(auth.login(email, PASSWORD).accessToken());
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(json, headers);
    }

    @Test
    void theApiSavesAndReadsOverHttpAndRefusesARep() {
        ResponseEntity<String> saved = rest.exchange(BINDINGS, HttpMethod.PUT,
                request(ADMIN_EMAIL, "{\"purpose\":\"CALL_CONSENT_HI\",\"templateName\":\"binding_test_consent\"}"), String.class);
        assertThat(saved.getStatusCode()).as(saved.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(saved.getBody()).contains("binding_test_consent", "\"custom\":true");

        ResponseEntity<String> read = rest.exchange(BINDINGS, HttpMethod.GET, request(ADMIN_EMAIL, null), String.class);
        assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(read.getBody()).contains("CALL_CONSENT_HI", "binding_test_consent", "BOOKING_CONFIRMATION", "NOT_SET");

        ResponseEntity<String> bad = rest.exchange(BINDINGS, HttpMethod.PUT,
                request(ADMIN_EMAIL, "{\"purpose\":\"CALL_CONSENT_HI\",\"templateName\":\"Not Valid\"}"), String.class);
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        ResponseEntity<String> asRep = rest.exchange(BINDINGS, HttpMethod.GET, request("rep1@test", null), String.class);
        assertThat(asRep.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        ResponseEntity<String> anonymous = rest.getForEntity(BINDINGS, String.class);
        assertThat(anonymous.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }
}
