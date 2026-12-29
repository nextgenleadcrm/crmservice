package com.kvs.crm.exotel;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.ExotelSettingsService;
import com.kvs.crm.channel.service.ExotelSettingsService.RotatedUrls;
import com.kvs.crm.channel.service.SettingsRateLimiter;
import com.kvs.crm.channel.service.ChannelSettings;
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

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * The Exotel URL secret and the ExoPhone: admin only, saved encrypted, rotated with a 24-hour grace period, and checked by
 * the webhook over HTTP. Runs against wacrm_test and clears the rows it creates.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "crm.public-url=https://crm.example.test")
@ActiveProfiles("test")
class ExotelSecretIT {

    static final String TENANT = RoutingFixtures.TENANT;
    static final String EXOPHONE = "+919900000092";
    static final String OTHER_EXOPHONE = "+919900000093";
    static final String BASE = "https://crm.example.test/crmservice/api/v1/public/webhooks/exotel";

    @Autowired TestRestTemplate rest;
    @Autowired ExotelSettingsService exotel;
    @Autowired ChannelSettings settings;
    @Autowired ExotelGuard guard;
    @Autowired SettingsRateLimiter limiter;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired java.time.Clock clock;

    UserRef admin;
    UserRef manager;
    UserRef rep;

    @BeforeEach
    void startClean() {
        jdbc.update("DELETE FROM acmedata.channel_secret WHERE provider = 'EXOTEL'");
        jdbc.update("DELETE FROM acmedata.exotel_config");
        jdbc.update("DELETE FROM common.channel_number WHERE provider = 'EXOTEL' AND external_id IN (?, ?)", DIGITS(EXOPHONE), DIGITS(OTHER_EXOPHONE));
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'exotel'");
        settings.invalidate();
        limiter.reset();
        admin = userRef("admin@test", "ADMIN");
        manager = userRef("manager@test", "MANAGER");
        rep = new UserRef(RoutingFixtures.RAVI, "REP");
    }

    private UserRef userRef(String email, String role) {
        return new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = ?", UUID.class, email), role);
    }

    private static <T> T inTenant(java.util.function.Supplier<T> action) {
        return TenantContext.callAs(TENANT, action::get);
    }

    /** The secret inside a URL: the part after ?k= */
    private static String secretIn(String url) {
        return url.substring(url.indexOf("?k=") + 3);
    }

    private HttpHeaders bearer(String email) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(auth.login(email, "Password@123").accessToken());
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    @Test
    void onlyAnAdminMayUseTheExotelSettings() {
        assertForbidden(() -> inTenant(() -> exotel.view(manager)));
        assertForbidden(() -> inTenant(() -> exotel.view(rep)));
        assertForbidden(() -> inTenant(() -> exotel.saveExophone(manager, EXOPHONE)));
        assertForbidden(() -> inTenant(() -> exotel.rotateSecret(rep)));
        assertThat(inTenant(settings::urlSecretState).current().set()).isFalse();
    }

    private static void assertForbidden(Runnable action) {
        ApiException ex = catchThrowableOfType(action::run, ApiException.class);
        assertThat(ex.status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ex.code()).isEqualTo("admins_only");
    }

    @Test
    void theExophoneLimitComesFromTheTenantsOwnSettingAndIsTenWhenNoneIsSaved() {
        assertThat(inTenant(() -> exotel.numberLimit())).as("no row: the default").isEqualTo(10);

        inTenant(() -> exotel.saveExophone(admin, EXOPHONE));
        jdbc.update("INSERT INTO acmedata.tenant_setting (name, value, updated_by, updated_at) VALUES ('exophone_limit', '1', ?, now()) "
                + "ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, updated_at = EXCLUDED.updated_at", admin.id());
        try {
            assertThat(inTenant(() -> exotel.numberLimit())).as("the saved value").isOne();
            ApiException refused = catchThrowableOfType(() -> inTenant(() -> exotel.saveExophone(admin, OTHER_EXOPHONE)),
                    ApiException.class);
            assertThat(refused.code()).isEqualTo("too_many_numbers");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.exotel_config", Integer.class))
                    .as("the second ExoPhone is not saved").isOne();
        } finally {
            jdbc.update("DELETE FROM acmedata.tenant_setting WHERE name = 'exophone_limit'");
        }
    }

    @Test
    void anExophoneMustBeInternationalAndAnotherOneAddsToTheTenant() {
        ApiException bad = catchThrowableOfType(() -> inTenant(() -> exotel.saveExophone(admin, "09900000092")), ApiException.class);
        assertThat(bad.code()).isEqualTo("exophone_not_e164");

        inTenant(() -> exotel.saveExophone(admin, EXOPHONE));
        assertThat(inTenant(() -> exotel.view(admin)).exophone()).isEqualTo(EXOPHONE);
        // The webhooks look the tenant up by the digits of the ExoPhone
        assertThat(jdbc.queryForObject("SELECT tenant_id FROM common.channel_number WHERE provider = 'EXOTEL' AND external_id = ?", String.class,
                DIGITS(EXOPHONE))).isEqualTo(TENANT);

        inTenant(() -> exotel.addExophone(admin, OTHER_EXOPHONE, "Sales line", null));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.exotel_config", Integer.class)).isEqualTo(2);
    }

    private static String DIGITS(String number) {
        return number.replaceAll("[^0-9]", "");
    }

    @Test
    void anExophoneOwnedByAnotherAccountIsRefused() {
        jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id) VALUES ('EXOTEL', ?, 'someone-else')", DIGITS(EXOPHONE));

        ApiException ex = catchThrowableOfType(() -> inTenant(() -> exotel.saveExophone(admin, EXOPHONE)), ApiException.class);

        assertThat(ex.code()).isEqualTo("exophone_owned_elsewhere");
    }

    @Test
    void aRotatedSecretIsAcceptedAndTheWrongOnesAreNot() {
        RotatedUrls first = inTenant(() -> exotel.rotateSecret(admin));
        String secret = secretIn(first.connectUrl());

        assertThat(first.connectUrl()).isEqualTo(BASE + "/connect?k=" + secret);
        assertThat(first.passthruUrl()).isEqualTo(BASE + "/passthru?k=" + secret);
        assertThat(first.previousSecretValidUntil()).as("the first secret has nothing before it").isNull();
        assertThat(guard.allowed(TENANT, secret)).isTrue();
        assertThat(guard.allowed(TENANT, secret.substring(1))).isFalse();
        assertThat(guard.allowed(TENANT, "")).isFalse();
        assertThat(guard.allowed(TENANT, null)).isFalse();
        // The secret belongs to its tenant: it opens nothing for a tenant that has none, or for no tenant
        assertThat(guard.allowed("another-tenant", secret)).isFalse();
        assertThat(guard.allowed(null, secret)).isFalse();
    }

    @Test
    void theSecretFromBeforeARotationWorksForADayThenNot() {
        String before = secretIn(inTenant(() -> exotel.rotateSecret(admin)).connectUrl());
        RotatedUrls after = inTenant(() -> exotel.rotateSecret(admin));
        String current = secretIn(after.connectUrl());

        Instant until = after.previousSecretValidUntil();
        assertThat(until).isBetween(clock.instant().plus(Duration.ofHours(23)), clock.instant().plus(Duration.ofHours(24).plusSeconds(60)));
        assertThat(guard.allowed(TENANT, before)).isTrue();
        assertThat(guard.allowed(TENANT, current)).isTrue();
        assertThat(inTenant(() -> exotel.view(admin)).previousSecretValidUntil()).isNotNull();

        // The grace period is over: the old secret is refused, the new one still works
        jdbc.update("UPDATE acmedata.channel_secret SET previous_until = ? WHERE provider = 'EXOTEL' AND name = 'url_secret'",
                Timestamp.from(clock.instant().minus(Duration.ofMinutes(1))));
        settings.invalidate();
        assertThat(guard.allowed(TENANT, before)).isFalse();
        assertThat(guard.allowed(TENANT, current)).isTrue();
    }

    @Test
    void theViewShowsTheBaseAndNeverTheSecret() throws Exception {
        String secret = secretIn(inTenant(() -> exotel.rotateSecret(admin)).connectUrl());

        var view = inTenant(() -> exotel.view(admin));

        assertThat(view.baseUrl()).isEqualTo(BASE);
        assertThat(view.secretSet()).isTrue();
        assertThat(view.toString()).doesNotContain(secret);
    }

    @Test
    void theSecretIsNeverLogged() {
        ch.qos.logback.classic.Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        root.addAppender(captured);
        String secret;
        try {
            secret = secretIn(inTenant(() -> exotel.rotateSecret(admin)).connectUrl());
            inTenant(() -> exotel.view(admin));
            settings.invalidate();
            guard.allowed(TENANT, secret);
        } finally {
            root.detachAppender(captured);
        }
        String leaked = secret;
        assertThat(captured.list).extracting(ILoggingEvent::getFormattedMessage).noneMatch(m -> m.contains(leaked));
    }

    @Test
    void theWebhookFindsTheTenantFirstAndAnswersOnlyItsSecret() {
        inTenant(() -> exotel.saveExophone(admin, EXOPHONE));
        String secret = secretIn(inTenant(() -> exotel.rotateSecret(admin)).passthruUrl());
        // The ExoPhone is sent as digits: the webhook keeps only the digits of To, and a "+" or "%2B" in a URL string is easy to mangle
        String to = "&To=" + DIGITS(EXOPHONE) + "&CallSid=exotel-secret-it";
        String passthru = "/api/v1/public/webhooks/exotel/passthru?k=";

        try {
            // Our ExoPhone and its tenant's secret: accepted (the event is stored for the job)
            assertThat(rest.getForEntity(passthru + secret + to, String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
            // Our ExoPhone, a wrong or missing secret: refused
            assertThat(rest.getForEntity(passthru + "nope" + to, String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(rest.getForEntity("/api/v1/public/webhooks/exotel/connect?" + to.substring(1), String.class).getStatusCode())
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
            // An ExoPhone this service does not own: there is no tenant secret to check, so even a real secret is refused
            assertThat(rest.getForEntity(passthru + secret + "&To=919999999999&CallSid=x", String.class).getStatusCode())
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(rest.getForEntity("/api/v1/public/webhooks/exotel/connect?k=" + secret + "&To=919999999999&CallSid=x", String.class)
                    .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.webhook_event WHERE source = 'EXOTEL' AND payload->>'CallSid' = 'exotel-secret-it'",
                    Integer.class)).isEqualTo(1);
        } finally {
            jdbc.update("DELETE FROM acmedata.job WHERE job_type = ?", ExotelPassthruJob.TYPE);
            jdbc.update("DELETE FROM acmedata.webhook_event WHERE source = 'EXOTEL' AND payload->>'CallSid' = 'exotel-secret-it'");
        }
    }

    @Test
    void theHttpSettingsFollowTheSameRules() {
        ResponseEntity<String> repView = rest.exchange("/api/v1/channel/settings/exotel", HttpMethod.GET,
                new HttpEntity<>(bearer("rep1@test")), String.class);
        assertThat(repView.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<String> rotated = rest.exchange("/api/v1/channel/settings/exotel/rotate-secret", HttpMethod.POST,
                new HttpEntity<>(bearer("admin@test")), String.class);
        assertThat(rotated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rotated.getBody()).contains("/connect?k=");

        ResponseEntity<String> view = rest.exchange("/api/v1/channel/settings/exotel", HttpMethod.GET,
                new HttpEntity<>(bearer("admin@test")), String.class);
        assertThat(view.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(view.getBody()).contains("\"secretSet\":true").doesNotContain("/connect?k=");
    }
}
