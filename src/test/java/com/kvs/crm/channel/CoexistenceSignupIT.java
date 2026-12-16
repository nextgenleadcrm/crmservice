package com.kvs.crm.channel;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.EmbeddedSignupService;
import com.kvs.crm.channel.service.EmbeddedSignupService.Session;
import com.kvs.crm.channel.service.SettingsRateLimiter;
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
 * Coexistence sign-up (docs/plans/29-whatsapp-coexistence.md, §2 and §10) against the fake Meta server. The number is found through
 * the WABA, nothing is registered, and the mode comes from the stored session, not from the browser. Runs against wacrm_test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class CoexistenceSignupIT {

    static final String TENANT = RoutingFixtures.TENANT;
    static final String PNID = "100000000000021";
    static final String OTHER_PNID = "100000000000022";
    static final String WABA = "200000000000021";
    static final String BUSINESS = "300000000000021";
    static final String CODE = "sentinel-code-coex-5b1e";
    static final String PIN = "481726";
    static final String PLATFORM_APP = "9876543211";
    static final String PLATFORM_SECRET = "sentinel-platform-secret-coex-7d2a";
    static final String PLATFORM_VERIFY = "sentinel-platform-verify-coex-3c9b";
    static final String CONFIG_ID = "555000112";
    static final String BUSINESS_TOKEN = "EAAB-business-token-coex-sentinel-9e4f1d2c";

    @DynamicPropertySource
    static void pointMetaAtTheFake(DynamicPropertyRegistry registry) {
        registry.add("crm.whatsapp-api.base-url", () -> "http://127.0.0.1:" + FakeMeta.port());
        registry.add("crm.meta-platform.app-id", () -> PLATFORM_APP);
        registry.add("crm.meta-platform.config-id", () -> CONFIG_ID);
        registry.add("crm.meta-platform.app-secret", () -> PLATFORM_SECRET);
        registry.add("crm.meta-platform.webhook-verify-token", () -> PLATFORM_VERIFY);
    }

    @Autowired EmbeddedSignupService signup;
    @Autowired SettingsRateLimiter limiter;
    @Autowired JdbcTemplate jdbc;

    UserRef admin;

    @BeforeEach
    void startClean() {
        FakeMeta.reset();
        limiter.reset();
        jdbc.update("DELETE FROM common.channel_number WHERE provider = 'WHATSAPP' AND external_id IN (?, ?)", PNID, OTHER_PNID);
        jdbc.update("DELETE FROM acmedata.whatsapp_config");
        jdbc.update("DELETE FROM acmedata.embedded_signup_session");
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area IN ('whatsapp.number', 'whatsapp.embedded')");
        admin = new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'admin@test'", UUID.class), "ADMIN");
        defaultMeta(true, List.of(PNID));
    }

    @Test
    void aReconnectClearsTheOneTimeSyncRowsOfTheEarlierConnection() {
        // An earlier connection of this number asked for its contacts and got them
        jdbc.update("INSERT INTO acmedata.phone_sync (phone_number_id, kind, state, asked_at) VALUES (?, 'CONTACTS', 'DONE', now()) "
                + "ON CONFLICT (phone_number_id, kind) DO UPDATE SET state = 'DONE'", PNID);

        Session session = inTenant(() -> signup.start(admin, "COEXISTENCE"));
        inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, null, BUSINESS, null));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.phone_sync WHERE phone_number_id = ?", Long.class, PNID))
                .as("a new connection may ask for its syncs again").isZero();
    }

    @Test
    void coexistenceFindsTheNumberOnTheAppSavesItAndNeverRegisters() {
        Session session = inTenant(() -> signup.start(admin, "COEXISTENCE"));
        assertThat(session.mode()).isEqualTo("COEXISTENCE");

        NumberView view = inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, null, BUSINESS, null));

        assertThat(view.phoneNumberId()).isEqualTo(PNID);
        assertThat(view.lastError()).isNull();
        assertThat(view.registeredAt()).as("stamped at connect, so it reads as connected").isNotNull();
        assertThat(jdbc.queryForObject("SELECT coexistence FROM acmedata.whatsapp_config WHERE phone_number_id = ?", Boolean.class, PNID))
                .isTrue();
        assertThat(jdbc.queryForObject("SELECT onboarded_at IS NOT NULL FROM acmedata.whatsapp_config WHERE phone_number_id = ?",
                Boolean.class, PNID)).isTrue();
        assertThat(FakeMeta.calls().stream().anyMatch(c -> c.path().endsWith("/register"))).as("no register call").isFalse();
    }

    @Test
    void theBrowsersHintMustBeOneOfTheNumbersOnTheApp() {
        defaultMeta(true, List.of(PNID));
        Session session = inTenant(() -> signup.start(admin, "COEXISTENCE"));

        assertRefused(() -> inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, OTHER_PNID, BUSINESS, null)),
                HttpStatus.UNPROCESSABLE_ENTITY, "number_not_on_biz_app");
        assertNothingSaved();
    }

    @Test
    void withTwoNumbersOnTheAppAndNoHintTheAdminChoosesOne() {
        defaultMeta(true, List.of(PNID, OTHER_PNID));
        Session session = inTenant(() -> signup.start(admin, "COEXISTENCE"));

        assertRefused(() -> inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, null, BUSINESS, null)),
                HttpStatus.UNPROCESSABLE_ENTITY, "coexistence_number_unknown");
        assertNothingSaved();
    }

    @Test
    void standardSignUpRefusesANumberThatIsOnTheAppAndRegistersNothing() {
        defaultMeta(true, List.of(PNID));
        Session session = inTenant(() -> signup.start(admin));

        assertRefused(() -> inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, PIN)),
                HttpStatus.UNPROCESSABLE_ENTITY, "number_on_biz_app");
        assertThat(FakeMeta.calls().stream().anyMatch(c -> c.path().endsWith("/register"))).as("no register call").isFalse();
        assertNothingSaved();
    }

    @Test
    void aCoexistenceNumberNotOnTheAppIsRefused() {
        defaultMeta(false, List.of());
        Session session = inTenant(() -> signup.start(admin, "COEXISTENCE"));

        assertRefused(() -> inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, null, BUSINESS, null)),
                HttpStatus.UNPROCESSABLE_ENTITY, "coexistence_number_unknown");
        assertNothingSaved();
    }

    @Test
    void theRetryRegisterRefusesACoexistenceNumber() {
        Session session = inTenant(() -> signup.start(admin, "COEXISTENCE"));
        inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, null, BUSINESS, null));

        assertRefused(() -> inTenant(() -> signup.register(admin, PNID, PIN)), HttpStatus.CONFLICT, "coexistence_no_register");
        assertThat(FakeMeta.calls().stream().anyMatch(c -> c.path().endsWith("/register"))).isFalse();
    }

    @Test
    void anUnknownModeIsRefused() {
        assertRefused(() -> inTenant(() -> signup.start(admin, "BUSINESS_APP_ONLY")), HttpStatus.BAD_REQUEST, "mode_unknown");
    }

    // ------------------------------------------------------------------ helpers

    private void defaultMeta(boolean onApp, List<String> numbersOnApp) {
        FakeMeta.reset();
        FakeMeta.reply("GET", "/v25.0/oauth/access_token", 200, "{\"access_token\":\"" + BUSINESS_TOKEN + "\"}");
        FakeMeta.reply("GET", "/v25.0/debug_token", 200, debugJson());
        FakeMeta.reply("GET", "/v25.0/" + PNID, 200, "{\"display_phone_number\":\"+91 98765 43221\",\"verified_name\":\"Acme Coex\","
                + "\"is_on_biz_app\":" + onApp + ",\"platform_type\":\"CLOUD_API\",\"id\":\"" + PNID + "\"}");
        StringBuilder data = new StringBuilder();
        for (String n : List.of(PNID, OTHER_PNID)) {
            if (data.length() > 0) {
                data.append(',');
            }
            data.append("{\"id\":\"").append(n).append("\",\"is_on_biz_app\":").append(numbersOnApp.contains(n)).append('}');
        }
        FakeMeta.reply("GET", "/v25.0/" + WABA + "/phone_numbers", 200, "{\"data\":[" + data + "]}");
        FakeMeta.reply("POST", "/v25.0/" + WABA + "/subscribed_apps", 200, "{\"success\":true}");
        FakeMeta.reply("POST", "/v25.0/" + PNID + "/register", 200, "{\"success\":true}");
    }

    private static String debugJson() {
        return "{\"data\":{\"is_valid\":true,\"app_id\":\"" + PLATFORM_APP + "\",\"expires_at\":0,"
                + "\"scopes\":[\"whatsapp_business_management\",\"whatsapp_business_messaging\"],"
                + "\"granular_scopes\":["
                + "{\"scope\":\"whatsapp_business_management\",\"target_ids\":[\"" + WABA + "\"]},"
                + "{\"scope\":\"whatsapp_business_messaging\",\"target_ids\":[\"" + WABA + "\"]}]}}";
    }

    private void assertNothingSaved() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.whatsapp_config", Integer.class)).isZero();
    }

    private static void assertRefused(Runnable action, HttpStatus status, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.status()).isEqualTo(status);
            assertThat(e.code()).isEqualTo(code);
        });
    }

    private static <T> T inTenant(Supplier<T> action) {
        return TenantContext.callAs(TENANT, action::get);
    }
}
