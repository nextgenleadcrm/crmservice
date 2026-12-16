package com.kvs.crm.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.EmbeddedSignupService;
import com.kvs.crm.channel.service.EmbeddedSignupService.Session;
import com.kvs.crm.channel.service.PhoneSyncService;
import com.kvs.crm.channel.service.PhoneSyncService.Kinds;
import com.kvs.crm.channel.service.SecretCipher;
import com.kvs.crm.channel.service.SettingsRateLimiter;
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

import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * One-time phone sync of a coexistence number (docs/plans/29-whatsapp-coexistence.md, §2 and §10). Turned on here by the property;
 * Meta is the fake server only. Each kind is asked once; a refusal puts it back, a silent failure leaves it ASKED.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "crm.whatsapp-coexistence.sync-enabled=true")
@ActiveProfiles("test")
class PhoneSyncIT {

    static final String TENANT = RoutingFixtures.TENANT;
    static final String PNID = "100000000000031";
    static final String WABA = "200000000000031";
    static final String BUSINESS = "300000000000031";
    static final String CODE = "sentinel-code-sync-6a2c";
    static final String PLATFORM_APP = "9876543212";
    static final String PLATFORM_SECRET = "sentinel-platform-secret-sync-8e1b";
    static final String PLATFORM_VERIFY = "sentinel-platform-verify-sync-0d7f";
    static final String CONFIG_ID = "555000113";
    static final String BUSINESS_TOKEN = "EAAB-business-token-sync-sentinel-2f8a6c";
    static final String SYNC_PATH = "/v25.0/" + PNID + "/smb_app_data";

    @DynamicPropertySource
    static void pointMetaAtTheFake(DynamicPropertyRegistry registry) {
        registry.add("crm.whatsapp-api.base-url", () -> "http://127.0.0.1:" + FakeMeta.port());
        registry.add("crm.meta-platform.app-id", () -> PLATFORM_APP);
        registry.add("crm.meta-platform.config-id", () -> CONFIG_ID);
        registry.add("crm.meta-platform.app-secret", () -> PLATFORM_SECRET);
        registry.add("crm.meta-platform.webhook-verify-token", () -> PLATFORM_VERIFY);
    }

    @Autowired EmbeddedSignupService signup;
    @Autowired PhoneSyncService sync;
    @Autowired SettingsRateLimiter limiter;
    @Autowired SecretCipher cipher;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired Clock clock;
    @Autowired com.kvs.crm.channel.service.MetaGraph graph;
    @Autowired com.kvs.crm.auth.service.LeadAccess access;

    UserRef admin;

    @BeforeEach
    void startClean() {
        limiter.reset();
        jdbc.update("DELETE FROM common.channel_number WHERE provider = 'WHATSAPP' AND external_id = ?", PNID);
        jdbc.update("DELETE FROM acmedata.whatsapp_config");
        jdbc.update("DELETE FROM acmedata.embedded_signup_session");
        jdbc.update("DELETE FROM acmedata.phone_sync");
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'whatsapp.phone_sync'");
        admin = new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'admin@test'", UUID.class), "ADMIN");
        FakeMeta.reset();
        meta(null);
        connectCoexistence();
    }

    @Test
    void contactsAreAskedOnceWithTheStateSyncType() {
        var view = inTenant(() -> sync.request(admin, PNID, new Kinds(true, false)));

        FakeMeta.Call call = FakeMeta.calls().stream().filter(c -> c.path().equals(SYNC_PATH)).findFirst().orElseThrow();
        assertThat(call.body()).contains("\"sync_type\":\"smb_app_state_sync\"");
        assertThat(call.authorization()).isEqualTo("Bearer " + BUSINESS_TOKEN);
        assertThat(state(view.kinds(), "CONTACTS").requestId()).isEqualTo("req-contacts-1");
        assertThat(state(view.kinds(), "CONTACTS").state()).isEqualTo("ASKED");
    }

    @Test
    void theSameKindCannotBeAskedTwice() {
        inTenant(() -> sync.request(admin, PNID, new Kinds(true, false)));

        assertRefused(() -> inTenant(() -> sync.request(admin, PNID, new Kinds(true, false))), HttpStatus.CONFLICT,
                "sync_already_requested");
        assertThat(FakeMeta.calls().stream().filter(c -> c.path().equals(SYNC_PATH)).count()).as("one call to Meta").isEqualTo(1);
    }

    @Test
    void historyIsAskedWithItsOwnType() {
        var view = inTenant(() -> sync.request(admin, PNID, new Kinds(false, true)));

        FakeMeta.Call call = FakeMeta.calls().stream().filter(c -> c.path().equals(SYNC_PATH)).findFirst().orElseThrow();
        assertThat(call.body()).contains("\"sync_type\":\"history\"");
        assertThat(state(view.kinds(), "HISTORY").state()).isEqualTo("ASKED");
    }

    @Test
    void aNamedRefusalPutsTheClaimBack() {
        FakeMeta.reply("POST", SYNC_PATH, 400, refusalBody());

        var view = inTenant(() -> sync.request(admin, PNID, new Kinds(true, false)));

        assertThat(state(view.kinds(), "CONTACTS").state()).as("claim put back so the admin can try again").isEqualTo("NOT_ASKED");
        assertThat(state(view.kinds(), "CONTACTS").lastErrorMessage()).isNotBlank();
    }

    @Test
    void aSilentFailureKeepsTheKindAskedBecauseMetaMayHaveTakenIt() {
        FakeMeta.reply("POST", SYNC_PATH, 200, "not json at all");

        var view = inTenant(() -> sync.request(admin, PNID, new Kinds(true, false)));

        assertThat(state(view.kinds(), "CONTACTS").state()).isEqualTo("ASKED");
        assertRefused(() -> inTenant(() -> sync.request(admin, PNID, new Kinds(true, false))), HttpStatus.CONFLICT,
                "sync_already_requested");
    }

    @Test
    void afterTwentyFourHoursNothingCanBeAsked() {
        // The window is read from the same clock the service uses (a fixed test clock), so the onboarding time is set from it.
        jdbc.update("UPDATE acmedata.whatsapp_config SET onboarded_at = ? WHERE phone_number_id = ?",
                java.sql.Timestamp.from(clock.instant().minus(java.time.Duration.ofHours(25))), PNID);

        assertRefused(() -> inTenant(() -> sync.request(admin, PNID, new Kinds(true, true))), HttpStatus.CONFLICT, "sync_window_closed");
        assertThat(FakeMeta.calls().stream().anyMatch(c -> c.path().equals(SYNC_PATH))).isFalse();
    }

    @Test
    void theSyncIsRefusedWhenTheFlagIsOff() {
        PhoneSyncService off = new PhoneSyncService(jdbc, cipher, graph, access, limiter, json, Clock.systemUTC(), false);
        assertRefused(() -> inTenant(() -> off.request(admin, PNID, new Kinds(true, false))), HttpStatus.SERVICE_UNAVAILABLE,
                "sync_disabled");
    }

    @Test
    void aStandardNumberHasNothingToBringIn() {
        jdbc.update("UPDATE acmedata.whatsapp_config SET coexistence = false WHERE phone_number_id = ?", PNID);

        assertRefused(() -> inTenant(() -> sync.request(admin, PNID, new Kinds(true, false))), HttpStatus.CONFLICT, "not_coexistence");
    }

    // ------------------------------------------------------------------ helpers

    private void connectCoexistence() {
        Session session = inTenant(() -> signup.start(admin, "COEXISTENCE"));
        inTenant(() -> signup.complete(admin, session.state(), CODE, WABA, null, BUSINESS, null));
    }

    /** Fake Meta for a coexistence connect, and the sync call's reply (null for the success reply). */
    private void meta(String syncReply) {
        FakeMeta.reset();
        FakeMeta.reply("GET", "/v25.0/oauth/access_token", 200, "{\"access_token\":\"" + BUSINESS_TOKEN + "\"}");
        FakeMeta.reply("GET", "/v25.0/debug_token", 200, "{\"data\":{\"is_valid\":true,\"app_id\":\"" + PLATFORM_APP + "\",\"expires_at\":0,"
                + "\"scopes\":[\"whatsapp_business_management\",\"whatsapp_business_messaging\"],\"granular_scopes\":["
                + "{\"scope\":\"whatsapp_business_management\",\"target_ids\":[\"" + WABA + "\"]},"
                + "{\"scope\":\"whatsapp_business_messaging\",\"target_ids\":[\"" + WABA + "\"]}]}}");
        FakeMeta.reply("GET", "/v25.0/" + PNID, 200, "{\"display_phone_number\":\"+91 98765 43231\",\"verified_name\":\"Acme Sync\","
                + "\"is_on_biz_app\":true,\"platform_type\":\"CLOUD_API\",\"id\":\"" + PNID + "\"}");
        FakeMeta.reply("GET", "/v25.0/" + WABA + "/phone_numbers", 200,
                "{\"data\":[{\"id\":\"" + PNID + "\",\"is_on_biz_app\":true}]}");
        FakeMeta.reply("POST", "/v25.0/" + WABA + "/subscribed_apps", 200, "{\"success\":true}");
        FakeMeta.reply("POST", SYNC_PATH, 200, syncReply != null ? syncReply : "{\"messaging_product\":\"whatsapp\",\"request_id\":\"req-contacts-1\"}");
    }

    private static String refusalBody() {
        return "{\"error\":{\"message\":\"Sync not allowed\",\"type\":\"OAuthException\",\"code\":100,\"fbtrace_id\":\"Tr1\"}}";
    }

    private static PhoneSyncService.KindState state(List<PhoneSyncService.KindState> kinds, String kind) {
        return kinds.stream().filter(k -> k.kind().equals(kind)).findFirst().orElseThrow();
    }

    private void assertRefused(Runnable action, HttpStatus status, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.status()).isEqualTo(status);
            assertThat(e.code()).isEqualTo(code);
        });
    }

    private static <T> T inTenant(Supplier<T> action) {
        return TenantContext.callAs(TENANT, action::get);
    }
}
