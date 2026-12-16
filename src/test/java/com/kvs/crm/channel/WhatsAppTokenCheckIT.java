package com.kvs.crm.channel;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.EmbeddedSignupService;
import com.kvs.crm.channel.service.EmbeddedSignupService.Session;
import com.kvs.crm.channel.service.SettingsRateLimiter;
import com.kvs.crm.channel.service.WhatsAppTokenCheck;
import com.kvs.crm.channel.service.WhatsAppNumberService;
import com.kvs.crm.channel.service.WhatsAppTokenCheck.Summary;
import com.kvs.crm.routing.RoutingFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The daily Embedded Signup token check (docs/plans/23-whatsapp-embedded-signup.md, §7) against the fake Meta server. A number is
 * connected through the real sign-up path, then debug_token is answered differently per case. Runs against wacrm_test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class WhatsAppTokenCheckIT {

    static final String TENANT = RoutingFixtures.TENANT;
    static final String PNID = "100000000000021";
    static final String WABA = "200000000000021";
    static final String BUSINESS = "300000000000021";
    static final String CODE = "sentinel-code-token-check";
    static final String PLATFORM_APP = "9876543210";
    static final String PLATFORM_SECRET = "sentinel-platform-secret-token-check";
    static final String PLATFORM_VERIFY = "sentinel-platform-verify-token-check";
    static final String BUSINESS_TOKEN = "EAAB-business-token-token-check";
    static final String DEBUG_PATH = "/v25.0/debug_token";

    @DynamicPropertySource
    static void pointMetaAtTheFake(DynamicPropertyRegistry registry) {
        registry.add("crm.whatsapp-api.base-url", () -> "http://127.0.0.1:" + FakeMeta.port());
        registry.add("crm.meta-platform.app-id", () -> PLATFORM_APP);
        registry.add("crm.meta-platform.config-id", () -> "555000222");
        registry.add("crm.meta-platform.app-secret", () -> PLATFORM_SECRET);
        registry.add("crm.meta-platform.webhook-verify-token", () -> PLATFORM_VERIFY);
    }

    @Autowired EmbeddedSignupService signup;
    @Autowired WhatsAppTokenCheck check;
    @Autowired WhatsAppNumberService numbers;
    @Autowired SettingsRateLimiter limiter;
    @Autowired JdbcTemplate jdbc;
    @Autowired Clock clock;

    UserRef admin;

    @BeforeEach
    void startClean() {
        FakeMeta.reset();
        limiter.reset();
        jdbc.update("DELETE FROM common.channel_number WHERE provider = 'WHATSAPP' AND external_id = ?", PNID);
        jdbc.update("DELETE FROM acmedata.whatsapp_config");
        jdbc.update("DELETE FROM acmedata.embedded_signup_session");
        jdbc.update("DELETE FROM acmedata.alert WHERE type = 'INTEGRATION_ERROR'");
        admin = new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'admin@test'", UUID.class), "ADMIN");
        FakeMeta.reply("GET", "/v25.0/oauth/access_token", 200, "{\"access_token\":\"" + BUSINESS_TOKEN + "\"}");
        FakeMeta.reply("GET", "/v25.0/" + PNID, 200, "{\"display_phone_number\":\"+91 98765 43221\",\"verified_name\":\"Token Check\",\"id\":\"" + PNID + "\"}");
        FakeMeta.reply("GET", "/v25.0/" + WABA + "/phone_numbers", 200, "{\"data\":[{\"id\":\"" + PNID + "\"}]}");
        FakeMeta.reply("POST", "/v25.0/" + WABA + "/subscribed_apps", 200, "{\"success\":true}");
        FakeMeta.reply("POST", "/v25.0/" + PNID + "/register", 200, "{\"success\":true}");
        answerDebug(true, PLATFORM_APP, 0, "whatsapp_business_management", "whatsapp_business_messaging");
        connect();
    }

    @Test
    void aValidTokenStoresItsExpiryAndAlertsFourteenDaysBefore() {
        answerDebug(true, PLATFORM_APP, in(Duration.ofDays(10)), "whatsapp_business_management", "whatsapp_business_messaging");

        Summary s = run();

        assertThat(s).isEqualTo(new Summary(1, 0, 0));
        assertThat(jdbc.queryForObject("SELECT token_expires_at IS NOT NULL FROM acmedata.whatsapp_config WHERE phone_number_id = ?",
                Boolean.class, PNID)).isTrue();
        assertThat(jdbc.queryForObject("SELECT disconnected_at FROM acmedata.whatsapp_config WHERE phone_number_id = ?", Instant.class, PNID))
                .isNull();
        assertThat(alerts("expires in 14 days")).isEqualTo(1);
    }

    @Test
    void aTokenExpiringWithinThreeDaysAlertsAgainAtThreeDays() {
        answerDebug(true, PLATFORM_APP, in(Duration.ofDays(2)), "whatsapp_business_management", "whatsapp_business_messaging");

        run();

        assertThat(alerts("expires in 3 days")).isEqualTo(1);
        assertThat(alerts("expires in 14 days")).isZero();
    }

    @Test
    void theSameAlertIsNotRaisedTwiceWhileItIsOpen() {
        answerDebug(true, PLATFORM_APP, in(Duration.ofDays(10)), "whatsapp_business_management", "whatsapp_business_messaging");

        run();
        run();

        assertThat(alerts("expires in 14 days")).isEqualTo(1);
    }

    @Test
    void aTokenMetaSaysIsInvalidMarksTheNumberDisconnectedAndAsksForReconnect() {
        answerDebug(false, PLATFORM_APP, 0, "whatsapp_business_management", "whatsapp_business_messaging");

        Summary s = run();

        assertThat(s).isEqualTo(new Summary(1, 1, 0));
        assertThat(jdbc.queryForObject("SELECT disconnect_reason FROM acmedata.whatsapp_config WHERE phone_number_id = ?", String.class, PNID))
                .isEqualTo("token_invalid");
        assertThat(jdbc.queryForObject("SELECT disconnected_at IS NOT NULL FROM acmedata.whatsapp_config WHERE phone_number_id = ?",
                Boolean.class, PNID)).isTrue();
        assertThat(alerts("stopped working")).isEqualTo(1);
        assertThat(inTenant(() -> numbers.status(admin)).reconnectNeeded())
                .as("the manager's status line asks for Reconnect").isTrue();
        assertThat(inTenant(() -> numbers.status(admin)).connected()).isFalse();
    }

    @Test
    void aTokenIssuedToAnotherAppIsUnusable() {
        answerDebug(true, "1111111111", 0, "whatsapp_business_management", "whatsapp_business_messaging");

        assertThat(run().unusable()).isEqualTo(1);
    }

    @Test
    void theOnDemandTestOfANumberCatchesAnInvalidTokenToo() {
        answerDebug(false, PLATFORM_APP, 0, "whatsapp_business_management", "whatsapp_business_messaging");

        inTenant(() -> numbers.test(admin, PNID));

        assertThat(jdbc.queryForObject("SELECT disconnect_reason FROM acmedata.whatsapp_config WHERE phone_number_id = ?", String.class, PNID))
                .isEqualTo("token_invalid");
        assertThat(jdbc.queryForObject("SELECT last_check_ok FROM acmedata.whatsapp_config WHERE phone_number_id = ?", Boolean.class, PNID))
                .isFalse();
        assertThat(alerts("stopped working")).isEqualTo(1);
    }

    @Test
    void aTokenThatLostAScopeIsUnusable() {
        answerDebug(true, PLATFORM_APP, 0, "whatsapp_business_management");

        assertThat(run().unusable()).isEqualTo(1);
    }

    @Test
    void aMetaErrorOnOneNumberChangesNothingAndIsCountedAsNotAnswered() {
        FakeMeta.reply("GET", DEBUG_PATH, 500, "{\"error\":{\"message\":\"temporarily unavailable\"}}");

        Summary s = run();

        assertThat(s.failed()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT disconnected_at IS NULL FROM acmedata.whatsapp_config WHERE phone_number_id = ?",
                Boolean.class, PNID)).isTrue();
    }

    @Test
    void sessionsPastTheirKeepTimeAreDeletedAndRecentOnesAreKept() {
        // the job compares with the injected clock (fixed in tests), so the rows are placed relative to that clock
        Instant now = clock.instant();
        jdbc.update("INSERT INTO acmedata.embedded_signup_session (state_hash, created_by, created_at, expires_at) VALUES (?, ?, ?, ?)",
                "old-hash", admin.id(), ts(now.minus(Duration.ofDays(5))), ts(now.minus(Duration.ofDays(5)).plus(Duration.ofMinutes(10))));
        jdbc.update("INSERT INTO acmedata.embedded_signup_session (state_hash, created_by, created_at, expires_at) VALUES (?, ?, ?, ?)",
                "recent-hash", admin.id(), ts(now), ts(now.plus(Duration.ofMinutes(5))));

        run();

        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.embedded_signup_session WHERE state_hash = 'old-hash'", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.embedded_signup_session WHERE state_hash = 'recent-hash'", Integer.class))
                .isEqualTo(1);
    }

    private void connect() {
        Session session = inTenant(() -> signup.start(admin));
        inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, PNID, BUSINESS, null));
    }

    private Summary run() {
        return inTenant(() -> check.checkTenant());
    }

    private long in(Duration d) {
        return clock.instant().plus(d).getEpochSecond();
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private int alerts(String text) {
        return jdbc.queryForObject("SELECT count(*) FROM acmedata.alert WHERE type = 'INTEGRATION_ERROR' AND message LIKE ?",
                Integer.class, "%" + text + "%");
    }

    /** Answers debug_token for every call of this test (the sign-up's own check and the token check alike). */
    private static void answerDebug(boolean valid, String app, long expiresAt, String... scopes) {
        StringBuilder list = new StringBuilder();
        StringBuilder granular = new StringBuilder();
        for (String scope : scopes) {
            if (list.length() > 0) list.append(',');
            list.append('"').append(scope).append('"');
            if (granular.length() > 0) granular.append(',');
            granular.append("{\"scope\":\"").append(scope).append("\",\"target_ids\":[\"").append(WABA).append("\"]}");
        }
        FakeMeta.reply("GET", DEBUG_PATH, 200, "{\"data\":{\"is_valid\":" + valid + ",\"app_id\":\"" + app + "\",\"expires_at\":"
                + expiresAt + ",\"scopes\":[" + list + "],\"granular_scopes\":[" + granular + "]}}");
    }

    private static <T> T inTenant(Supplier<T> action) {
        return TenantContext.callAs(TENANT, action::get);
    }
}
