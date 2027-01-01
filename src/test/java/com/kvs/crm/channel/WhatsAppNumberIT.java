package com.kvs.crm.channel;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.MetaCallException;
import com.kvs.crm.channel.service.SettingsRateLimiter;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.channel.service.WhatsAppAppSettingsService;
import com.kvs.crm.channel.service.WhatsAppAppSettingsService.SaveRequest;
import com.kvs.crm.channel.service.WhatsAppNumberService;
import com.kvs.crm.channel.service.WhatsAppNumberService.NumberRequest;
import com.kvs.crm.channel.service.WhatsAppNumberService.NumberView;
import com.kvs.crm.routing.RoutingFixtures;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * The business number: checked with a fake Meta server, saved encrypted, tested, reset, and shown to managers without
 * secrets. Runs against wacrm_test and clears the number rows it creates.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class WhatsAppNumberIT {

    static final String TENANT = RoutingFixtures.TENANT;
    static final String PNID = "100000000000001";
    static final String OTHER_PNID = "100000000000002";
    static final String WABA = "200000000000090";
    static final String TOKEN = "sentinel-access-token-9d4e7b21c0ffee";
    static final String PIN = "481726";
    static final String APP_ID = "1234567890";
    static final String APP_SECRET = "sentinel-app-secret-7f3a9c1e";
    static final String VERIFY = "sentinel-verify-token-5b2d8e0f";
    static final String EXPIRED = "{\"error\":{\"message\":\"Error validating access token: Session has expired\","
            + "\"type\":\"OAuthException\",\"code\":190,\"error_subcode\":463,\"fbtrace_id\":\"AitTrace123\"}}";

    @DynamicPropertySource
    static void pointMetaAtTheFake(DynamicPropertyRegistry registry) {
        registry.add("crm.whatsapp-api.base-url", () -> "http://127.0.0.1:" + FakeMeta.port());
    }

    @Autowired TestRestTemplate rest;
    @Autowired WhatsAppNumberService numbers;
    @Autowired TemplateService templates;
    @Autowired WhatsAppAppSettingsService appSettings;
    @Autowired ChannelSettings settings;
    @Autowired SettingsRateLimiter limiter;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    UserRef admin;
    UserRef manager;
    UserRef rep;

    @BeforeEach
    void startClean() {
        FakeMeta.reset();
        limiter.reset();
        jdbc.update("DELETE FROM acmedata.channel_secret WHERE provider = 'WHATSAPP'");
        jdbc.update("DELETE FROM common.channel_number WHERE provider = 'WHATSAPP' AND external_id IN (?, ?)", PNID, OTHER_PNID);
        jdbc.update("DELETE FROM acmedata.whatsapp_config");
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area IN ('whatsapp.number', 'whatsapp.app')");
        settings.invalidate();
        admin = userRef("admin@test", "ADMIN");
        manager = userRef("manager@test", "MANAGER");
        rep = new UserRef(RoutingFixtures.RAVI, "REP");
        inTenant(() -> appSettings.save(admin, new SaveRequest(APP_ID, APP_SECRET, VERIFY)));
        defaultMeta();
    }

    @Test
    void a_saved_token_that_cannot_be_decrypted_is_flagged_and_never_returned() throws Exception {
        inTenant(() -> numbers.save(admin, request(PNID, PIN)));
        assertThat(inTenant(() -> numbers.list(admin)).get(0).tokenUnreadable()).isFalse();

        // CRM_ENCRYPTION_KEY changed since the token was saved: the stored value no longer decrypts
        jdbc.update("UPDATE acmedata.whatsapp_config SET access_token_enc = ? WHERE phone_number_id = ?", "not-a-valid-ciphertext", PNID);

        NumberView view = inTenant(() -> numbers.list(admin)).get(0);
        assertThat(view.tokenUnreadable()).isTrue();
        assertThat(view.accessTokenSet()).isTrue();
        assertThat(json.writeValueAsString(view)).doesNotContain(TOKEN).doesNotContain("not-a-valid-ciphertext");
    }

    private UserRef userRef(String email, String role) {
        return new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = ?", UUID.class, email), role);
    }

    /** Service calls that touch the tenant schema run in the tenant context, as the controllers do */
    private static <T> T inTenant(Supplier<T> action) {
        return TenantContext.callAs(TENANT, action::get);
    }

    private static NumberRequest request(String pnid, String pin) {
        return new NumberRequest(pnid, WABA, TOKEN, pin);
    }

    private void defaultMeta() {
        FakeMeta.reply("GET", "/v25.0/" + PNID, 200,
                "{\"display_phone_number\":\"+91 98765 43210\",\"verified_name\":\"Acme Health\",\"id\":\"" + PNID + "\"}");
        FakeMeta.reply("GET", "/v25.0/" + WABA + "/phone_numbers", 200, "{\"data\":[{\"id\":\"" + PNID + "\"}]}");
        FakeMeta.reply("POST", "/v25.0/" + PNID + "/register", 200, "{\"success\":true}");
        FakeMeta.reply("POST", "/v25.0/" + WABA + "/subscribed_apps", 200, "{\"success\":true}");
        FakeMeta.reply("GET", "/v25.0/" + WABA + "/subscribed_apps", 200,
                "{\"data\":[{\"whatsapp_business_api_data\":{\"id\":\"" + APP_ID + "\",\"name\":\"CRM\"}}]}");
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    @Test
    void savingChecksWithMetaAndStoresTheTokenEncrypted() {
        NumberView view = inTenant(() -> numbers.save(admin, request(PNID, PIN)));

        assertThat(view.displayPhone()).isEqualTo("+91 98765 43210");
        assertThat(view.verifiedName()).isEqualTo("Acme Health");
        assertThat(view.accessTokenSet()).isTrue();
        assertThat(view.registeredAt()).isNotNull();
        assertThat(view.subscribedAppsAt()).isNotNull();
        assertThat(view.lastCheckOk()).isTrue();
        assertThat(view.lastError()).isNull();

        String stored = jdbc.queryForObject("SELECT access_token_enc FROM acmedata.whatsapp_config WHERE phone_number_id = ?", String.class, PNID);
        assertThat(stored).startsWith("v1:").doesNotContain(TOKEN);
        assertThat(inTenant(() -> settings.accessToken(PNID))).isEqualTo(TOKEN);
        assertThat(settings.accessToken(PNID)).as("sends outside a tenant get nothing").isEmpty();
        assertThat(jdbc.queryForObject("SELECT tenant_id FROM common.channel_number WHERE provider = 'WHATSAPP' AND external_id = ?", String.class, PNID))
                .isEqualTo(TENANT);
        assertThat(jdbc.queryForObject("SELECT array_to_string(fields, ',') FROM acmedata.settings_audit WHERE area = 'whatsapp.number' ORDER BY id DESC LIMIT 1", String.class))
                .isEqualTo("phone_number_id,waba_id,access_token,registration");
    }

    @Test
    void editingASavedNumberWithoutATokenKeepsTheSavedOne() {
        inTenant(() -> numbers.save(admin, request(PNID, null)));

        NumberView view = inTenant(() -> numbers.save(admin, new NumberRequest(PNID, WABA, null, null, "Front desk")));

        assertThat(view.label()).isEqualTo("Front desk");
        assertThat(inTenant(() -> settings.accessToken(PNID))).isEqualTo(TOKEN);
        assertThat(jdbc.queryForObject("SELECT array_to_string(fields, ',') FROM acmedata.settings_audit WHERE area = 'whatsapp.number' ORDER BY id DESC LIMIT 1", String.class))
                .isEqualTo("phone_number_id,waba_id,label");

        // A new number still needs a token
        assertThatThrownBy(() -> inTenant(() -> numbers.save(admin, new NumberRequest("1999999999999999", WABA, null, null, null))))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("access_token_required");
    }

    @Test
    void aRejectedTokenSavesNothingAndNamesTheStep() {
        FakeMeta.reply("GET", "/v25.0/" + PNID, 400, EXPIRED);

        MetaCallException ex = catchThrowableOfType(() -> inTenant(() -> numbers.save(admin, request(PNID, PIN))), MetaCallException.class);

        assertThat(ex.error().step()).isEqualTo("verify_number");
        assertThat(ex.error().code()).isEqualTo(190);
        assertThat(ex.error().subcode()).isEqualTo(463);
        assertThat(ex.error().fbtraceId()).isEqualTo("AitTrace123");
        assertThat(count("SELECT count(*) FROM acmedata.whatsapp_config")).isZero();
        assertThat(count("SELECT count(*) FROM common.channel_number WHERE external_id = ?", PNID)).isZero();
    }

    @Test
    void aNumberOutsideTheAccountIsRefused() {
        FakeMeta.reply("GET", "/v25.0/" + WABA + "/phone_numbers", 200, "{\"data\":[{\"id\":\"999999999999999\"}]}");

        ApiException ex = catchThrowableOfType(() -> inTenant(() -> numbers.save(admin, request(PNID, PIN))), ApiException.class);

        assertThat(ex.code()).isEqualTo("number_not_in_waba");
        assertThat(count("SELECT count(*) FROM acmedata.whatsapp_config")).isZero();
    }

    @Test
    void aNumberOwnedByAnotherAccountIsRefused() {
        jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id) VALUES ('WHATSAPP', ?, 'someone-else')", PNID);

        ApiException ex = catchThrowableOfType(() -> inTenant(() -> numbers.save(admin, request(PNID, PIN))), ApiException.class);

        assertThat(ex.code()).isEqualTo("number_owned_elsewhere");
        assertThat(count("SELECT count(*) FROM acmedata.whatsapp_config")).isZero();
    }

    @Test
    void theNumberCarriesItsAccountSoATemplateWebhookFindsTheTenant() {
        inTenant(() -> numbers.save(admin, request(PNID, PIN)));

        assertThat(jdbc.queryForObject("SELECT waba_id FROM common.channel_number WHERE provider = 'WHATSAPP' AND external_id = ?", String.class, PNID))
                .isEqualTo(WABA);
        assertThat(templates.tenantForWaba(WABA)).contains(TENANT);
        assertThat(templates.tenantForWaba("299999999999999")).isEmpty();

        inTenant(() -> {
            numbers.reset(admin);
            return null;
        });
        assertThat(templates.tenantForWaba(WABA)).as("removing the number removes the route").isEmpty();
    }

    @Test
    void anAccountOfAnotherTenantIsRefused() {
        jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id, waba_id) VALUES ('WHATSAPP', ?, 'someone-else', ?)", OTHER_PNID, WABA);

        ApiException ex = catchThrowableOfType(() -> inTenant(() -> numbers.save(admin, request(PNID, PIN))), ApiException.class);

        assertThat(ex.code()).isEqualTo("waba_owned_elsewhere");
        assertThat(count("SELECT count(*) FROM acmedata.whatsapp_config")).isZero();
    }

    @Test
    void aFailedRegistrationStillSavesAndShowsWhy() {
        FakeMeta.reply("POST", "/v25.0/" + PNID + "/register", 400,
                "{\"error\":{\"message\":\"The PIN is incorrect\",\"code\":133,\"fbtrace_id\":\"RegTrace\"}}");

        NumberView view = inTenant(() -> numbers.save(admin, request(PNID, PIN)));

        assertThat(view.registeredAt()).isNull();
        assertThat(view.subscribedAppsAt()).isNotNull();
        assertThat(view.lastCheckOk()).isFalse();
        assertThat(view.lastError().step()).isEqualTo("register");
        assertThat(view.lastError().code()).isEqualTo(133);
        assertThat(jdbc.queryForObject("SELECT outcome FROM acmedata.settings_audit WHERE area = 'whatsapp.number' ORDER BY id DESC LIMIT 1", String.class))
                .isEqualTo("saved_with_meta_error");
    }

    @Test
    void aFailedSubscriptionStillSavesAndShowsWhy() {
        FakeMeta.reply("POST", "/v25.0/" + WABA + "/subscribed_apps", 400,
                "{\"error\":{\"message\":\"Permission denied\",\"code\":200}}");

        NumberView view = inTenant(() -> numbers.save(admin, request(PNID, PIN)));

        assertThat(view.subscribedAppsAt()).isNull();
        assertThat(view.registeredAt()).isNotNull();
        assertThat(view.lastError().step()).isEqualTo("subscribed_apps");
    }

    @Test
    void withoutAPinNoRegistrationIsAttempted() {
        NumberView view = inTenant(() -> numbers.save(admin, request(PNID, null)));

        assertThat(FakeMeta.calls()).noneMatch(c -> c.path().endsWith("/register"));
        assertThat(view.registeredAt()).isNull();
        assertThat(view.lastCheckOk()).isTrue();
    }

    @Test
    void testChecksTheSubscriptionAndRecordsIt() {
        inTenant(() -> numbers.save(admin, request(PNID, PIN)));
        FakeMeta.reply("GET", "/v25.0/" + WABA + "/subscribed_apps", 200,
                "{\"data\":[{\"whatsapp_business_api_data\":{\"id\":\"999999\"}}]}");

        NumberView bad = inTenant(() -> numbers.test(admin));
        assertThat(bad.lastCheckOk()).isFalse();
        assertThat(bad.lastError().step()).isEqualTo("subscription");

        defaultMeta();
        NumberView good = inTenant(() -> numbers.test(admin));
        assertThat(good.lastCheckOk()).isTrue();
        assertThat(good.lastError()).isNull();
    }

    @Test
    void testReportsAnExpiredTokenWithoutRemovingIt() {
        inTenant(() -> numbers.save(admin, request(PNID, PIN)));
        FakeMeta.reply("GET", "/v25.0/" + PNID, 400, EXPIRED);

        NumberView view = inTenant(() -> numbers.test(admin));

        assertThat(view.lastCheckOk()).isFalse();
        assertThat(view.lastError().step()).isEqualTo("verify_number");
        assertThat(view.lastError().code()).isEqualTo(190);
        assertThat(view.accessTokenSet()).isTrue();
    }

    @Test
    void savingAnotherNumberAddsItAndTheFirstStaysTheDefault() {
        inTenant(() -> numbers.save(admin, request(PNID, PIN)));
        FakeMeta.reply("GET", "/v25.0/" + WABA + "/phone_numbers", 200,
                "{\"data\":[{\"id\":\"" + PNID + "\"},{\"id\":\"" + OTHER_PNID + "\"}]}");
        FakeMeta.reply("GET", "/v25.0/" + OTHER_PNID, 200,
                "{\"display_phone_number\":\"+91 90000 00002\",\"verified_name\":\"Second line\",\"id\":\"" + OTHER_PNID + "\"}");

        NumberView view = inTenant(() -> numbers.save(admin, request(OTHER_PNID, null)));

        assertThat(view.phoneNumberId()).isEqualTo(OTHER_PNID);
        assertThat(view.isDefault()).as("the first number stays the tenant's default").isFalse();
        assertThat(count("SELECT count(*) FROM acmedata.whatsapp_config WHERE phone_number_id = ? AND is_default", PNID)).isOne();
        assertThat(count("SELECT count(*) FROM common.channel_number WHERE external_id = ? AND tenant_id = ?", PNID, TENANT)).isOne();
        assertThat(count("SELECT count(*) FROM common.channel_number WHERE external_id = ? AND tenant_id = ?", OTHER_PNID, TENANT)).isOne();
        assertThat(count("SELECT count(*) FROM acmedata.whatsapp_config WHERE is_default")).as("one default per tenant").isOne();
    }

    @Test
    void theNumberLimitComesFromTheTenantsOwnSettingAndIsFifteenWhenNoneIsSaved() {
        assertThat(inTenant(() -> numbers.numberLimit())).as("no row: the default").isEqualTo(15);

        inTenant(() -> numbers.save(admin, request(PNID, PIN)));
        FakeMeta.reply("GET", "/v25.0/" + OTHER_PNID, 200,
                "{\"display_phone_number\":\"+91 90000 00002\",\"verified_name\":\"Second line\",\"id\":\"" + OTHER_PNID + "\"}");
        jdbc.update("INSERT INTO acmedata.tenant_setting (name, value, updated_by, updated_at) VALUES ('whatsapp_number_limit', '1', ?, now()) "
                + "ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, updated_at = EXCLUDED.updated_at", admin.id());
        try {
            assertThat(inTenant(() -> numbers.numberLimit())).as("the saved value").isOne();
            ApiException refused = catchThrowableOfType(() -> inTenant(() -> numbers.save(admin, request(OTHER_PNID, null))),
                    ApiException.class);
            assertThat(refused.code()).isEqualTo("too_many_numbers");
            assertThat(count("SELECT count(*) FROM acmedata.whatsapp_config")).as("the second number is not saved").isOne();
        } finally {
            jdbc.update("DELETE FROM acmedata.tenant_setting WHERE name = 'whatsapp_number_limit'");
        }
    }

    @Test
    void resetRemovesTheNumberAndItsToken() {
        inTenant(() -> numbers.save(admin, request(PNID, PIN)));

        inTenant(() -> {
            numbers.reset(admin);
            return null;
        });

        assertThat(inTenant(() -> numbers.view(admin))).isNull();
        assertThat(count("SELECT count(*) FROM common.channel_number WHERE external_id = ?", PNID)).isZero();
        assertThat(inTenant(() -> settings.accessToken(PNID))).isEmpty();
    }

    @Test
    void theManagerSeesTheStatusButNotTheToken() throws Exception {
        inTenant(() -> numbers.save(admin, request(PNID, PIN)));

        var status = inTenant(() -> numbers.status(manager));

        assertThat(status.connected()).isTrue();
        assertThat(status.displayPhone()).isEqualTo("+91 98765 43210");
        assertThat(json.writeValueAsString(status)).doesNotContain(TOKEN, PIN, PNID, WABA);
        assertThatRepIsRefused(() -> inTenant(() -> numbers.status(rep)));
    }

    private static void assertThatRepIsRefused(Runnable action) {
        ApiException ex = catchThrowableOfType(action::run, ApiException.class);
        assertThat(ex.code()).isEqualTo("managers_only");
    }

    @Test
    void theSettingsRefuseTheEleventhChangeInAMinute() {
        HttpHeaders headers = bearer("admin@test");
        for (int i = 0; i < 10; i++) {
            assertThat(putNumber(headers, PNID).getStatusCode()).as("change %d", i + 1).isEqualTo(HttpStatus.OK);
        }
        ResponseEntity<String> eleventh = putNumber(headers, PNID);
        assertThat(eleventh.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(eleventh.getBody()).contains("too_many_requests");
    }

    @Test
    void aMetaRefusalOverHttpIsA422WithTheDetails() {
        FakeMeta.reply("GET", "/v25.0/" + PNID, 400, EXPIRED);

        ResponseEntity<String> response = putNumber(bearer("admin@test"), PNID);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(response.getBody()).contains("meta_rejected", "verify_number", "AitTrace123").doesNotContain(TOKEN);
    }

    @Test
    void theHttpSaveHidesTheTokenAndThePinFromResponsesAndLogs() throws Exception {
        ch.qos.logback.classic.Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        root.addAppender(captured);
        ResponseEntity<String> response;
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("phoneNumberId", PNID);
            body.put("wabaId", WABA);
            body.put("accessToken", TOKEN);
            body.put("pin", PIN);
            response = rest.exchange("/api/v1/channel/settings/whatsapp/number", HttpMethod.PUT,
                    new HttpEntity<>(json.writeValueAsString(body), bearer("admin@test")), String.class);
        } finally {
            root.detachAppender(captured);
        }

        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).doesNotContain(TOKEN, PIN);
        assertThat(captured.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(m -> m.contains(TOKEN) || m.contains(PIN));
    }

    @Test
    void aRepCannotChangeTheNumberOverHttp() {
        HttpHeaders headers = bearer("rep1@test");
        ResponseEntity<String> response = putNumber(headers, PNID);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void theStatusEndpointIsReadableByAManagerOverHttp() {
        inTenant(() -> numbers.save(admin, request(PNID, PIN)));
        ResponseEntity<String> response = rest.exchange("/api/v1/channel/whatsapp/status", HttpMethod.GET,
                new HttpEntity<>(bearer("manager@test")), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"connected\":true").doesNotContain(TOKEN);
    }

    private HttpHeaders bearer(String email) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(auth.login(email, "Password@123").accessToken());
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private ResponseEntity<String> putNumber(HttpHeaders headers, String pnid) {
        Map<String, Object> body = new HashMap<>();
        body.put("phoneNumberId", pnid);
        body.put("wabaId", WABA);
        body.put("accessToken", TOKEN);
        body.put("pin", PIN);
        try {
            return rest.exchange("/api/v1/channel/settings/whatsapp/number", HttpMethod.PUT,
                    new HttpEntity<>(json.writeValueAsString(body), headers), String.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
