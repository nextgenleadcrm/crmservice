package com.kvs.crm.channel;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.EmbeddedSignupRefused;
import com.kvs.crm.channel.service.EmbeddedSignupService;
import com.kvs.crm.channel.service.EmbeddedSignupService.Session;
import com.kvs.crm.channel.service.SecretCipher;
import com.kvs.crm.channel.service.SettingsRateLimiter;
import com.kvs.crm.channel.service.WhatsAppNumberService;
import com.kvs.crm.channel.service.WhatsAppNumberService.NumberRequest;
import com.kvs.crm.channel.service.WhatsAppNumberService.NumberView;
import com.kvs.crm.routing.RoutingFixtures;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Embedded Signup (docs/plans/23-whatsapp-embedded-signup.md, §4 and §12) against the fake Meta server. The platform app is set
 * here, never a real one, and no call reaches the real Graph API. Runs against wacrm_test and clears the rows it creates.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class EmbeddedSignupIT {

    static final String TENANT = RoutingFixtures.TENANT;
    static final String PNID = "100000000000011";
    static final String OTHER_PNID = "100000000000012";
    static final String WABA = "200000000000011";
    static final String BUSINESS = "300000000000011";
    static final String CODE = "sentinel-code-7c1f0a9e";
    static final String PIN = "481726";
    static final String PLATFORM_APP = "9876543210";
    static final String PLATFORM_SECRET = "sentinel-platform-secret-41c8e0";
    static final String PLATFORM_VERIFY = "sentinel-platform-verify-2e9a";
    static final String CONFIG_ID = "555000111";
    static final String BUSINESS_TOKEN = "EAAB-business-token-sentinel-6d2f9c1a0b";
    static final String OTHER_TENANT = "99999999-0000-4000-8000-00000000cafe";

    @DynamicPropertySource
    static void pointMetaAtTheFake(DynamicPropertyRegistry registry) {
        registry.add("crm.whatsapp-api.base-url", () -> "http://127.0.0.1:" + FakeMeta.port());
        registry.add("crm.meta-platform.app-id", () -> PLATFORM_APP);
        registry.add("crm.meta-platform.config-id", () -> CONFIG_ID);
        registry.add("crm.meta-platform.app-secret", () -> PLATFORM_SECRET);
        registry.add("crm.meta-platform.webhook-verify-token", () -> PLATFORM_VERIFY);
    }

    @Autowired EmbeddedSignupService signup;
    @Autowired WhatsAppNumberService numbers;
    @Autowired SettingsRateLimiter limiter;
    @Autowired SecretCipher cipher;
    @Autowired JdbcTemplate jdbc;

    UserRef admin;
    UserRef rep;

    @BeforeEach
    void startClean() {
        FakeMeta.reset();
        limiter.reset();
        jdbc.update("DELETE FROM common.channel_number WHERE provider = 'WHATSAPP' AND external_id IN (?, ?)", PNID, OTHER_PNID);
        jdbc.update("DELETE FROM acmedata.whatsapp_config");
        jdbc.update("DELETE FROM acmedata.embedded_signup_session");
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area IN ('whatsapp.number', 'whatsapp.embedded')");
        admin = new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'admin@test'", UUID.class), "ADMIN");
        rep = new UserRef(RoutingFixtures.RAVI, "REP");
        defaultMeta();
    }

    // ------------------------------------------------------------------ the happy path and its records

    @Test
    void connectingSavesTheNumberEncryptedWithItsPlatformKindSubscribesAndRegisters() {
        Session session = inTenant(() -> signup.start(admin));
        NumberView view = inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN));

        assertThat(view.phoneNumberId()).isEqualTo(PNID);
        assertThat(view.isDefault()).as("the first number is the default").isTrue();
        assertThat(view.metaApp()).isEqualTo("PLATFORM");
        assertThat(view.tokenSource()).isEqualTo("EMBEDDED");
        assertThat(view.businessId()).isEqualTo(BUSINESS);
        assertThat(view.lastError()).isNull();
        assertThat(view.registeredAt()).isNotNull();
        assertThat(view.subscribedAppsAt()).isNotNull();

        assertThat(jdbc.queryForObject("SELECT meta_app FROM common.channel_number WHERE external_id = ?", String.class, PNID))
                .isEqualTo("PLATFORM");
        String stored = jdbc.queryForObject("SELECT access_token_enc FROM acmedata.whatsapp_config WHERE phone_number_id = ?",
                String.class, PNID);
        assertThat(stored).doesNotContain(BUSINESS_TOKEN);
        assertThat(cipher.decrypt(stored)).isEqualTo(BUSINESS_TOKEN);
        assertThat(jdbc.queryForObject("SELECT outcome FROM acmedata.embedded_signup_session WHERE id = ?", String.class, session.id()))
                .isEqualTo("CONNECTED");
        assertThat(jdbc.queryForObject("SELECT action FROM acmedata.settings_audit WHERE area = 'whatsapp.embedded'", String.class))
                .isEqualTo("connected");
    }

    @Test
    void theDebugTokenCallUsesTheAppTokenNotTheBusinessToken() {
        Session session = inTenant(() -> signup.start(admin));
        inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN));

        FakeMeta.Call debug = FakeMeta.calls().stream().filter(c -> c.path().equals("/v25.0/debug_token")).findFirst().orElseThrow();
        assertThat(debug.authorization()).isEqualTo("Bearer " + PLATFORM_APP + "|" + PLATFORM_SECRET);
        assertThat(debug.query()).contains("input_token=" + BUSINESS_TOKEN);
        FakeMeta.Call subscribe = FakeMeta.calls().stream().filter(c -> c.path().equals("/v25.0/" + WABA + "/subscribed_apps")
                && c.method().equals("POST")).findFirst().orElseThrow();
        assertThat(subscribe.authorization()).isEqualTo("Bearer " + BUSINESS_TOKEN);
    }

    @Test
    void noSecretAppearsInAnyStoredRecordOrAuditRow() {
        Session session = inTenant(() -> signup.start(admin));
        inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN));

        String records = jdbc.queryForObject("SELECT string_agg(concat_ws(' ', outcome, last_step, error::text, waba_id, phone_number_id, "
                + "meta_session_id), ' ') FROM acmedata.embedded_signup_session", String.class)
                + jdbc.queryForObject("SELECT string_agg(concat_ws(' ', action, outcome, fields::text), ' ') "
                + "FROM acmedata.settings_audit", String.class)
                + jdbc.queryForObject("SELECT string_agg(concat_ws(' ', phone_number_id, label, last_error::text), ' ') "
                + "FROM acmedata.whatsapp_config", String.class);
        assertThat(records).doesNotContain(BUSINESS_TOKEN, CODE, PIN, session.state(), PLATFORM_SECRET);
        assertThat(jdbc.queryForObject("SELECT state_hash FROM acmedata.embedded_signup_session", String.class))
                .isNotEqualTo(session.state()).hasSize(64);
    }

    @Test
    void theStateIsOneUseOnly() {
        Session session = inTenant(() -> signup.start(admin));
        inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN));

        assertRefused(() -> inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN)),
                HttpStatus.CONFLICT, "session_used");
    }

    @Test
    void aStateNotIssuedHereIsNotFound() {
        assertRefused(() -> inTenant(() -> signup.complete(admin, "not-a-state-we-issued", CODE, WABA, PNID, BUSINESS, PIN)),
                HttpStatus.BAD_REQUEST, "session_not_found");
    }

    @Test
    void aStateStartedByAnotherAdminIsRefused() {
        Session session = inTenant(() -> signup.start(admin));
        // another admin's sign-up: the state was made for someone else (only one admin exists in the test seed)
        jdbc.update("UPDATE acmedata.embedded_signup_session SET created_by = ? WHERE id = ?", UUID.randomUUID(), session.id());
        assertRefused(() -> inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN)),
                HttpStatus.FORBIDDEN, "session_not_yours");
    }

    @Test
    void anOldStateIsRefused() {
        Session session = inTenant(() -> signup.start(admin));
        // the clock is fixed in tests, so age the row against its own created_at
        jdbc.update("UPDATE acmedata.embedded_signup_session SET expires_at = created_at - interval '1 second' WHERE id = ?", session.id());
        assertRefused(() -> inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN)),
                HttpStatus.GONE, "session_expired");
    }

    @Test
    void aRepCannotStartASignUp() {
        assertRefused(() -> inTenant(() -> signup.start(rep)), HttpStatus.FORBIDDEN, null);
    }

    // ------------------------------------------------------------------ checks that refuse and save nothing

    @Test
    void aTokenMetaRefusesToVouchForSavesNothing() {
        FakeMeta.reply("GET", "/v25.0/debug_token", 200, "{\"data\":{\"is_valid\":false,\"app_id\":\"" + PLATFORM_APP + "\"}}");
        Session session = inTenant(() -> signup.start(admin));

        assertRefused(() -> inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN)),
                HttpStatus.UNPROCESSABLE_ENTITY, "token_not_valid");
        assertNothingSaved();
        assertThat(outcomeOf(session)).isEqualTo("REFUSED");
    }

    @Test
    void aTokenIssuedToAnotherAppIsRefused() {
        FakeMeta.reply("GET", "/v25.0/debug_token", 200, debugJson("1111111111", WABA, true));
        Session session = inTenant(() -> signup.start(admin));

        assertRefused(() -> inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN)),
                HttpStatus.UNPROCESSABLE_ENTITY, "token_not_valid");
        assertNothingSaved();
    }

    @Test
    void aTokenWithoutTheWabaGrantIsRefused() {
        FakeMeta.reply("GET", "/v25.0/debug_token", 200, debugJson(PLATFORM_APP, "200000000000999", true));
        Session session = inTenant(() -> signup.start(admin));

        assertRefused(() -> inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN)),
                HttpStatus.UNPROCESSABLE_ENTITY, "waba_not_granted");
        assertNothingSaved();
    }

    @Test
    void aNumberOutsideTheWabaIsRefused() {
        FakeMeta.reply("GET", "/v25.0/" + WABA + "/phone_numbers", 200, "{\"data\":[{\"id\":\"" + OTHER_PNID + "\"}]}");
        Session session = inTenant(() -> signup.start(admin));

        assertRefused(() -> inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN)),
                HttpStatus.UNPROCESSABLE_ENTITY, "number_not_in_waba");
        assertNothingSaved();
    }

    @Test
    void aNumberAnotherTenantOwnsIsRefused() {
        jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id, waba_id) VALUES ('WHATSAPP', ?, ?, ?)",
                PNID, OTHER_TENANT, "200000000000777");
        Session session = inTenant(() -> signup.start(admin));

        assertRefused(() -> inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN)),
                HttpStatus.CONFLICT, "number_owned_elsewhere");
        assertNothingSaved();
    }

    @Test
    void aWabaAnotherTenantOwnsIsRefused() {
        jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id, waba_id) VALUES ('WHATSAPP', ?, ?, ?)",
                OTHER_PNID, OTHER_TENANT, WABA);
        Session session = inTenant(() -> signup.start(admin));

        assertRefused(() -> inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN)),
                HttpStatus.CONFLICT, "waba_owned_elsewhere");
        assertNothingSaved();
    }

    @Test
    void aCodeMetaRefusesToExchangeIsRefused() {
        FakeMeta.reply("GET", "/v25.0/oauth/access_token", 400,
                "{\"error\":{\"message\":\"This authorization code has expired.\",\"code\":100,\"fbtrace_id\":\"AtraceX\"}}");
        Session session = inTenant(() -> signup.start(admin));

        assertThatThrownBy(() -> inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN)))
                .isInstanceOfSatisfying(EmbeddedSignupRefused.class, e -> {
                    assertThat(e.code()).isEqualTo("code_exchange_failed");
                    assertThat(e.meta().step()).isEqualTo("exchange_code");
                    assertThat(e.meta().fbtraceId()).isEqualTo("AtraceX");
                });
        assertNothingSaved();
    }

    // ------------------------------------------------------------------ retries, reconnect, manual saves, removal

    @Test
    void aFailedSubscriptionStillSavesAndCanBeRetried() {
        FakeMeta.reply("POST", "/v25.0/" + WABA + "/subscribed_apps", 400,
                "{\"error\":{\"message\":\"Temporary failure\",\"code\":2,\"fbtrace_id\":\"AtraceS\"}}");
        Session session = inTenant(() -> signup.start(admin));
        NumberView saved = inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN));

        assertThat(saved.subscribedAppsAt()).isNull();
        assertThat(saved.lastError().step()).isEqualTo("subscribed_apps");
        assertThat(saved.lastCheckOk()).isFalse();

        FakeMeta.reply("POST", "/v25.0/" + WABA + "/subscribed_apps", 200, "{\"success\":true}");
        NumberView retried = inTenant(() -> signup.subscribe(admin, PNID));
        assertThat(retried.subscribedAppsAt()).isNotNull();
        assertThat(retried.lastError()).isNull();
    }

    @Test
    void aWrongPinSavesTheNumberWithTheRegistrationErrorAndRetryRegisters() {
        FakeMeta.reply("POST", "/v25.0/" + PNID + "/register", 400,
                "{\"error\":{\"message\":\"The PIN is incorrect\",\"code\":133005,\"fbtrace_id\":\"AtraceR\"}}");
        Session session = inTenant(() -> signup.start(admin));
        NumberView saved = inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN));

        assertThat(saved.registeredAt()).isNull();
        assertThat(saved.lastError().step()).isEqualTo("register");

        FakeMeta.reply("POST", "/v25.0/" + PNID + "/register", 200, "{\"success\":true}");
        NumberView retried = inTenant(() -> signup.register(admin, PNID, PIN));
        assertThat(retried.registeredAt()).isNotNull();
        assertThat(retried.lastError()).isNull();
    }

    @Test
    void reconnectReplacesTheTokenAndKeepsTheLabelAndDefault() {
        Session first = inTenant(() -> signup.start(admin));
        inTenant(() -> signup.complete(admin, first.state(), CODE, WABA, PNID, BUSINESS, PIN));
        jdbc.update("UPDATE acmedata.whatsapp_config SET label = 'Front desk' WHERE phone_number_id = ?", PNID);

        Session second = inTenant(() -> signup.start(admin));
        NumberView again = inTenant(() -> signup.complete(admin, second.state(), CODE, WABA, PNID, BUSINESS, PIN));

        assertThat(again.label()).isEqualTo("Front desk");
        assertThat(again.isDefault()).isTrue();
        assertThat(jdbc.queryForList("SELECT action FROM acmedata.settings_audit WHERE area = 'whatsapp.embedded' ORDER BY id",
                String.class)).containsExactly("connected", "reconnected");
    }

    @Test
    void aManualSaveOfAPlatformNumberIsRefused() {
        Session session = inTenant(() -> signup.start(admin));
        inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN));

        assertThatThrownBy(() -> inTenant(() -> numbers.save(admin, new NumberRequest(PNID, WABA, "a-typed-token-of-20-plus-characters", null))))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("number_connected_via_meta"));
    }

    @Test
    void removingAnEmbeddedNumberUnsubscribesItsWaba() {
        Session session = inTenant(() -> signup.start(admin));
        inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN));
        FakeMeta.reply("DELETE", "/v25.0/" + WABA + "/subscribed_apps", 200, "{\"success\":true}");

        inTenant(() -> { numbers.remove(admin, PNID); return null; });

        assertThat(FakeMeta.calls()).anyMatch(c -> c.method().equals("DELETE") && c.path().equals("/v25.0/" + WABA + "/subscribed_apps"));
        assertThat(jdbc.queryForObject("SELECT outcome FROM acmedata.settings_audit WHERE action = 'removed'", String.class)).isEqualTo("ok");
    }

    @Test
    void aFailedUnsubscribeStillRemovesTheNumberAndIsAudited() {
        Session session = inTenant(() -> signup.start(admin));
        inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN));
        // no reply for DELETE: the fake answers 500, and the number must still go

        inTenant(() -> { numbers.remove(admin, PNID); return null; });

        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.whatsapp_config WHERE phone_number_id = ?", Integer.class, PNID))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT outcome FROM acmedata.settings_audit WHERE action = 'removed'", String.class))
                .isEqualTo("unsubscribe_failed");
    }

    @Test
    void theEventEndpointRecordsACancelWithoutChangingANumber() {
        Session session = inTenant(() -> signup.start(admin));
        inTenant(() -> { signup.event(admin, session.id(), "CANCEL", "pick_waba", null, null, null); return null; });

        assertThat(outcomeOf(session)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.whatsapp_config", Integer.class)).isZero();
    }

    @Test
    void aRepCannotReadTheConnectStatus() {
        assertRefused(() -> inTenant(() -> signup.status(rep)), HttpStatus.FORBIDDEN, null);
    }

    @Test
    void theStatusReportsTheAppIdsButNoSecret() {
        var status = inTenant(() -> signup.status(admin));
        assertThat(status.enabled()).isTrue();
        assertThat(status.appId()).isEqualTo(PLATFORM_APP);
        assertThat(status.configId()).isEqualTo(CONFIG_ID);
        assertThat(status.toString()).doesNotContain(PLATFORM_SECRET);
    }

    // ------------------------------------------------------------------ helpers

    /** Meta's answers for a clean connect. Each test changes only the answer it is about. */
    private void defaultMeta() {
        FakeMeta.reply("GET", "/v25.0/oauth/access_token", 200, "{\"access_token\":\"" + BUSINESS_TOKEN + "\"}");
        FakeMeta.reply("GET", "/v25.0/debug_token", 200, debugJson(PLATFORM_APP, WABA, true));
        FakeMeta.reply("GET", "/v25.0/" + PNID, 200,
                "{\"display_phone_number\":\"+91 98765 43211\",\"verified_name\":\"Acme Health Two\",\"id\":\"" + PNID + "\"}");
        FakeMeta.reply("GET", "/v25.0/" + WABA + "/phone_numbers", 200, "{\"data\":[{\"id\":\"" + PNID + "\"}]}");
        FakeMeta.reply("POST", "/v25.0/" + WABA + "/subscribed_apps", 200, "{\"success\":true}");
        FakeMeta.reply("POST", "/v25.0/" + PNID + "/register", 200, "{\"success\":true}");
    }

    private static String debugJson(String appId, String wabaId, boolean valid) {
        return "{\"data\":{\"is_valid\":" + valid + ",\"app_id\":\"" + appId + "\",\"expires_at\":0,"
                + "\"scopes\":[\"whatsapp_business_management\",\"whatsapp_business_messaging\"],"
                + "\"granular_scopes\":["
                + "{\"scope\":\"whatsapp_business_management\",\"target_ids\":[\"" + wabaId + "\"]},"
                + "{\"scope\":\"whatsapp_business_messaging\",\"target_ids\":[\"" + wabaId + "\"]}]}}";
    }

    private String outcomeOf(Session session) {
        return jdbc.queryForObject("SELECT outcome FROM acmedata.embedded_signup_session WHERE id = ?", String.class, session.id());
    }

    private void assertNothingSaved() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.whatsapp_config", Integer.class)).isZero();
        // this tenant owns no row for the number (another tenant's row, when a test puts one there, is that tenant's)
        List<String> owners = jdbc.queryForList("SELECT tenant_id FROM common.channel_number WHERE external_id = ?", String.class, PNID);
        assertThat(owners).doesNotContain(TENANT);
    }

    private static void assertRefused(Runnable action, HttpStatus status, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.status()).isEqualTo(status);
            if (code != null) {
                assertThat(e.code()).isEqualTo(code);
            }
        });
    }

    /** Service calls that touch the tenant schema run in the tenant context, as the controllers do. */
    private static <T> T inTenant(Supplier<T> action) {
        return TenantContext.callAs(TENANT, action::get);
    }
}
