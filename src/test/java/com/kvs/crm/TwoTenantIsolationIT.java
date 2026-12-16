package com.kvs.crm;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.core.tenancy.TenantJobs;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.BillingSwitchService;
import com.kvs.crm.channel.service.ExotelSettingsService;
import com.kvs.crm.channel.service.WhatsAppNumberService;
import com.kvs.crm.channel.service.WhatsAppNumberService.NumberRequest;
import com.kvs.crm.exotel.ExotelGuard;
import java.util.ArrayList;
import com.kvs.crm.channel.service.BillingSwitchService.SwitchRequest;
import com.kvs.crm.channel.service.BillingSwitchService.Switches;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.auth.service.WhatsAppRecoveryCodeSender;
import com.kvs.crm.channel.service.SendingNumber;
import com.kvs.crm.channel.service.SignatureVerifier;
import com.kvs.crm.channel.service.TemplateBindings;
import com.kvs.crm.channel.service.TemplateBindings.Purpose;
import com.kvs.crm.channel.service.WhatsAppClient;
import com.kvs.crm.channel.service.WhatsAppAppSettingsService;
import com.kvs.crm.channel.service.WhatsAppAppSettingsService.SaveRequest;
import com.kvs.crm.routing.RoutingFixtures;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.routing.service.BusinessHoursService;
import com.kvs.crm.routing.service.ManualAssignService;
import com.kvs.crm.routing.service.TeamBoard;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterAll;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Two tenants on one database (docs/plans/18-second-tenant.md): the test tenant (acmedata) and a scratch tenant "beta"
 * (schema scratchb, built from database/master/03_tenant_schema.sql, dropped at the end). Checks that one tenant's Meta app
 * values, webhook events, managers and leads never reach the other. The scratch schema has to exist before the application
 * starts, because the tenancy startup check refuses a schema-map that names a missing schema.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"kvs.tenancy.schema-map=" + RoutingFixtures.TENANT + "=acmedata," + TwoTenantIsolationIT.TENANT_B + "=scratchb",
                "crm.meta-platform.app-secret=" + TwoTenantIsolationIT.PLATFORM_SECRET,
                "crm.meta-platform.webhook-verify-token=" + TwoTenantIsolationIT.PLATFORM_VERIFY})
@ActiveProfiles("test")
// Its own context (two tenants) is closed after the class: each cached context keeps a connection pool, and Postgres allows 100
@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
class TwoTenantIsolationIT {

    static final String TENANT_A = RoutingFixtures.TENANT;
    static final String TENANT_B = "b0000000-0000-4000-8000-0000000000b2";
    static final String PNID_A = "700000000000001";
    static final String PNID_B = "700000000000002";
    static final String EXOPHONE_A = "+918000000001";
    static final String EXOPHONE_B = "+918000000002";
    static final String SECRET_A = "sentinel-secret-of-tenant-a-91c3";
    static final String SECRET_B = "sentinel-secret-of-tenant-b-47d8";
    static final String TOKEN_A = "sentinel-token-of-tenant-a-1f2e";
    static final String TOKEN_B = "sentinel-token-of-tenant-b-8a6c";
    static final String WEBHOOK = "/api/v1/public/webhooks/whatsapp";
    static final String PLATFORM_SECRET = "sentinel-platform-app-secret-5e0d";
    static final String PLATFORM_VERIFY = "sentinel-platform-verify-token-2b7a";

    static {
        createBetaSchema();
    }

    @Autowired TestRestTemplate rest;
    @Autowired WhatsAppAppSettingsService appSettings;
    @Autowired BillingSwitchService billing;
    @Autowired TemplateBindings templateBindings;
    @Autowired ChannelSettings settings;
    @Autowired SignatureVerifier verifier;
    @Autowired TeamBoard board;
    @Autowired ManualAssignService assigns;
    @Autowired BusinessHoursService hoursService;
    @Autowired BusinessHours hours;
    @Autowired JdbcTemplate jdbc;
    @Autowired ExotelSettingsService exotelSettings;
    @Autowired com.kvs.crm.domain.BrandLogoService logos;
    @Autowired ExotelGuard exotelGuard;
    @Autowired WhatsAppNumberService numbers;
    @Autowired TenantJobs tenantJobs;

    UserRef adminA;
    UserRef adminB;
    UUID managerB;

    private static void createBetaSchema() {
        String url = System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/wacrm_test");
        if (!url.contains("_test")) {
            throw new IllegalStateException("This test builds and drops a schema: it runs only against a *_test database, not " + url);
        }
        try (Connection c = DriverManager.getConnection(url, System.getenv().getOrDefault("DB_USERNAME", "postgres"), System.getenv("DB_PASSWORD"));
             Statement st = c.createStatement()) {
            String sql = Files.readString(Path.of("..", "database", "master", "03_tenant_schema.sql"))
                    .replace("__TENANT_SCHEMA__", "scratchb").replace("__TENANT_ID__", TENANT_B);
            st.execute("DROP SCHEMA IF EXISTS scratchb CASCADE");
            st.execute(sql);
        } catch (Exception e) {
            throw new IllegalStateException("Could not build the scratch tenant schema scratchb", e);
        }
    }

    @AfterAll
    static void dropBetaSchema() throws Exception {
        String url = System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/wacrm_test");
        try (Connection c = DriverManager.getConnection(url, System.getenv().getOrDefault("DB_USERNAME", "postgres"), System.getenv("DB_PASSWORD"));
             Statement st = c.createStatement()) {
            st.execute("DROP SCHEMA IF EXISTS scratchb CASCADE");
        }
    }

    @BeforeEach
    void setUp() {
        clean();
        adminA = new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'admin@test'", UUID.class), "ADMIN");
        UUID adminBId = newUser("new-admin@beta.example.test", "ADMIN");
        managerB = newUser("new-manager@beta.example.test", "MANAGER");
        adminB = new UserRef(adminBId, "ADMIN");
        jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id, label) VALUES ('WHATSAPP', ?, ?, 'test a'), ('WHATSAPP', ?, ?, 'test b')",
                PNID_A, TENANT_A, PNID_B, TENANT_B);
    }

    @AfterEach
    void tearDown() {
        clean();
        RoutingFixtures.cleanLeads(jdbc);
    }

    private void clean() {
        jdbc.update("DELETE FROM acmedata.channel_secret WHERE provider = 'WHATSAPP'");
        jdbc.update("DELETE FROM scratchb.channel_secret");
        for (String schema : List.of("acmedata", "scratchb")) {
            jdbc.update("DELETE FROM " + schema + ".job");
            jdbc.update("DELETE FROM " + schema + ".webhook_event");
        }
        jdbc.update("DELETE FROM scratchb.settings_audit");
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'channel.billing'");
        jdbc.update("DELETE FROM acmedata.tenant_setting");
        jdbc.update("DELETE FROM scratchb.tenant_setting");
        jdbc.update("DELETE FROM acmedata.template_binding");
        jdbc.update("DELETE FROM scratchb.template_binding");
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'channel.template_binding'");
        for (String schema : List.of("acmedata", "scratchb")) {
            jdbc.update("DELETE FROM " + schema + ".business_hours");
            jdbc.update("INSERT INTO " + schema + ".business_hours (day_of_week, open_time, close_time) VALUES "
                    + "(1,'10:00','19:00'),(2,'10:00','19:00'),(3,'10:00','19:00'),(4,'10:00','19:00'),(5,'10:00','19:00'),(6,'10:00','19:00'),(7,NULL,NULL)");
        }
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'business_hours'");
        jdbc.update("DELETE FROM common.channel_number WHERE provider = 'WHATSAPP' AND external_id IN (?, ?)", PNID_A, PNID_B);
        // Exotel (B5): this test's ExoPhones and URL secrets only
        jdbc.update("DELETE FROM acmedata.channel_secret WHERE provider = 'EXOTEL'");
        jdbc.update("DELETE FROM scratchb.channel_secret WHERE provider = 'EXOTEL'");
        jdbc.update("DELETE FROM acmedata.exotel_config WHERE exophone IN (?, ?)", EXOPHONE_A, EXOPHONE_B);
        jdbc.update("DELETE FROM scratchb.exotel_config WHERE exophone IN (?, ?)", EXOPHONE_A, EXOPHONE_B);
        jdbc.update("DELETE FROM common.channel_number WHERE provider = 'EXOTEL' AND external_id IN (?, ?)", digitsOf(EXOPHONE_A), digitsOf(EXOPHONE_B));
        jdbc.update("DELETE FROM common.platform_setting WHERE name = 'public_url'");
        jdbc.update("DELETE FROM common.users WHERE email LIKE 'new-%@beta.example.test'");
        settings.invalidate();
    }

    @Test
    void aPlatformNumberTakesEventsOnlyFromThePlatformAppAndATenantNumberNeverFromIt() throws Exception {
        saveBoth();
        jdbc.update("UPDATE common.channel_number SET meta_app = 'PLATFORM' WHERE provider = 'WHATSAPP' AND external_id = ?", PNID_A);
        byte[] forA = eventFor(PNID_A);
        byte[] forB = eventFor(PNID_B);

        // A's own app can no longer inject events for its number once it is on the platform app
        assertThat(post(forA, sign(SECRET_A, forA))).isEqualTo(HttpStatus.OK);
        assertThat(events("acmedata")).isZero();
        // The platform app's signature is accepted for A's platform number
        assertThat(post(forA, sign(PLATFORM_SECRET, forA))).isEqualTo(HttpStatus.OK);
        assertThat(events("acmedata")).isEqualTo(1);
        // B's number is still a tenant number: the platform's signature does not open it
        assertThat(post(forB, sign(PLATFORM_SECRET, forB))).isEqualTo(HttpStatus.OK);
        assertThat(events("scratchb")).isZero();
        assertThat(post(forB, sign(SECRET_B, forB))).isEqualTo(HttpStatus.OK);
        assertThat(events("scratchb")).isEqualTo(1);
    }

    @Test
    void theHandshakeAcceptsThePlatformVerifyTokenAsWellAsEachTenantsOwn() {
        saveBoth();
        assertThat(rest.getForEntity(WEBHOOK + "?hub.mode=subscribe&hub.verify_token=" + PLATFORM_VERIFY + "&hub.challenge=ch-1", String.class)
                .getBody()).isEqualTo("ch-1");
        assertThat(rest.getForEntity(WEBHOOK + "?hub.mode=subscribe&hub.verify_token=wrong-token&hub.challenge=ch-2", String.class)
                .getStatusCode().value()).isEqualTo(403);
    }

    private UUID newUser(String email, String role) {
        return jdbc.queryForObject("INSERT INTO common.users (tenant_id, name, email, password_hash, role) "
                + "VALUES (?, ?, ?, 'not-a-real-hash', ?) RETURNING id", UUID.class, TENANT_B, "Beta " + role, email, role);
    }

    private void saveBoth() {
        TenantContext.runAs(TENANT_A, () -> appSettings.save(adminA, new SaveRequest("1111111111", SECRET_A, TOKEN_A)));
        TenantContext.runAs(TENANT_B, () -> appSettings.save(adminB, new SaveRequest("2222222222", SECRET_B, TOKEN_B)));
    }

    private static String sign(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }

    private static byte[] eventFor(String phoneNumberId) {
        return ("{\"object\":\"whatsapp_business_account\",\"entry\":[{\"id\":\"waba-x\",\"changes\":[{\"field\":\"messages\",\"value\":{"
                + "\"messaging_product\":\"whatsapp\",\"metadata\":{\"display_phone_number\":\"15550000000\",\"phone_number_id\":\"" + phoneNumberId + "\"}}}]}]}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private HttpStatus post(byte[] body, String signature) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (signature != null) {
            headers.set("X-Hub-Signature-256", signature);
        }
        return HttpStatus.valueOf(rest.exchange(WEBHOOK, HttpMethod.POST, new HttpEntity<>(body, headers), String.class).getStatusCode().value());
    }

    private int events(String schema) {
        return jdbc.queryForObject("SELECT count(*) FROM " + schema + ".webhook_event", Integer.class);
    }

    @Test
    void oneTenantSavingItsAppLeavesTheOthersValuesUntouched() {
        TenantContext.runAs(TENANT_A, () -> appSettings.save(adminA, new SaveRequest("1111111111", SECRET_A, TOKEN_A)));
        String before = jdbc.queryForObject("SELECT value_enc FROM acmedata.channel_secret WHERE name = 'app_secret'", String.class);

        TenantContext.runAs(TENANT_B, () -> appSettings.save(adminB, new SaveRequest("2222222222", SECRET_B, TOKEN_B)));

        assertThat(jdbc.queryForObject("SELECT value_enc FROM acmedata.channel_secret WHERE name = 'app_secret'", String.class)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.channel_secret", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scratchb.channel_secret", Integer.class)).isEqualTo(3);
        assertThat(settings.appSecrets()).containsEntry(TENANT_A, SECRET_A).containsEntry(TENANT_B, SECRET_B);
        // Each tenant's Settings page shows its own values only
        assertThat(TenantContext.callAs(TENANT_A, settings::appState).appId()).isEqualTo("1111111111");
        assertThat(TenantContext.callAs(TENANT_B, settings::appState).appId()).isEqualTo("2222222222");
    }

    @Test
    void aTenantThatHasNotSavedItsAppIsRefusedWhileTheOtherKeepsWorking() throws Exception {
        TenantContext.runAs(TENANT_A, () -> appSettings.save(adminA, new SaveRequest("1111111111", SECRET_A, TOKEN_A)));

        assertThat(settings.appSecrets()).containsOnlyKeys(TENANT_A);
        byte[] forB = eventFor(PNID_B);
        // B has no app secret: nothing can sign for B, and A's signature does not open B's number
        assertThat(post(forB, sign(SECRET_A, forB))).isEqualTo(HttpStatus.OK);
        assertThat(events("scratchb")).isZero();
        byte[] forA = eventFor(PNID_A);
        assertThat(post(forA, sign(SECRET_A, forA))).isEqualTo(HttpStatus.OK);
        assertThat(events("acmedata")).isEqualTo(1);
    }

    @Test
    void anEventIsStoredOnlyForTheTenantWhoseSecretSignedIt() throws Exception {
        saveBoth();
        byte[] forB = eventFor(PNID_B);
        byte[] forA = eventFor(PNID_A);

        // A signs an event for B's number: Meta would never do this, so it is dropped (200, nothing stored anywhere)
        assertThat(post(forB, sign(SECRET_A, forB))).isEqualTo(HttpStatus.OK);
        assertThat(events("scratchb")).isZero();
        assertThat(events("acmedata")).isZero();
        // B signs an event for A's number: dropped too
        assertThat(post(forA, sign(SECRET_B, forA))).isEqualTo(HttpStatus.OK);
        assertThat(events("acmedata")).isZero();

        // Each tenant's own app signs its own number: stored in that tenant's schema only
        assertThat(post(forB, sign(SECRET_B, forB))).isEqualTo(HttpStatus.OK);
        assertThat(events("scratchb")).isEqualTo(1);
        assertThat(events("acmedata")).isZero();
        assertThat(post(forA, sign(SECRET_A, forA))).isEqualTo(HttpStatus.OK);
        assertThat(events("acmedata")).isEqualTo(1);
        assertThat(events("scratchb")).isEqualTo(1);

        // A signature nobody holds, or none at all, is refused
        assertThat(post(forA, sign("some-other-app-secret-0000", forA))).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(post(forA, null)).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void theHandshakeAcceptsEitherTenantsVerifyTokenAndNoOther() {
        saveBoth();

        assertThat(verifier.verifyTokenMatches(TOKEN_A)).isTrue();
        assertThat(verifier.verifyTokenMatches(TOKEN_B)).isTrue();
        assertThat(verifier.verifyTokenMatches("sentinel-token-of-nobody-0000")).isFalse();
    }

    @Test
    void aManagerSeesAndAssignsToTheirOwnTenantOnly() {
        Instant now = Instant.now();
        List<Object> inA = TenantContext.callAs(TENANT_A, () -> board.assignees(now)).stream().map(m -> m.get("userId")).toList();
        List<Object> inB = TenantContext.callAs(TENANT_B, () -> board.assignees(now)).stream().map(m -> m.get("userId")).toList();

        assertThat(inA).contains(RoutingFixtures.MANAGER).doesNotContain(managerB);
        assertThat(inB).contains(managerB).doesNotContain(RoutingFixtures.MANAGER, RoutingFixtures.RAVI);

        UUID lead = RoutingFixtures.newLead(jdbc, null, null);
        UserRef manager = new UserRef(RoutingFixtures.MANAGER, "MANAGER");
        assertThatThrownBy(() -> TenantContext.runAs(TENANT_A, () -> assigns.reassign(manager, lead, managerB, "other tenant", now)))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("not_a_rep"));
        // The same manager can still give the lead to a rep of their own tenant
        TenantContext.runAs(TENANT_A, () -> assigns.reassign(manager, lead, RoutingFixtures.MEENA, "own tenant", now));
        assertThat(jdbc.queryForObject("SELECT assigned_to FROM acmedata.deals WHERE id = ?", UUID.class, lead)).isEqualTo(RoutingFixtures.MEENA);
    }

    @Test
    void eachTenantKeepsItsOwnBillingSwitches() {
        TenantContext.runAs(TENANT_A, () -> billing.save(adminA, new SwitchRequest(true, null)));
        // B has chosen nothing: it does not inherit A's switch
        assertThat(TenantContext.callAs(TENANT_B, () -> billing.view(adminB))).isEqualTo(new Switches(false, false));

        TenantContext.runAs(TENANT_B, () -> billing.save(adminB, new SwitchRequest(null, true)));
        assertThat(TenantContext.callAs(TENANT_A, () -> billing.view(adminA))).isEqualTo(new Switches(true, false));
        assertThat(TenantContext.callAs(TENANT_B, () -> billing.view(adminB))).isEqualTo(new Switches(false, true));

        // B switching its own off leaves A's on, and each choice sits in its own schema, logged in its own audit
        TenantContext.runAs(TENANT_B, () -> billing.save(adminB, new SwitchRequest(null, false)));
        assertThat(TenantContext.callAs(TENANT_A, () -> billing.view(adminA))).isEqualTo(new Switches(true, false));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.tenant_setting", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scratchb.tenant_setting", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT updated_by FROM acmedata.tenant_setting", UUID.class)).isEqualTo(adminA.id());
        assertThat(jdbc.queryForObject("SELECT updated_by FROM scratchb.tenant_setting", UUID.class)).isEqualTo(adminB.id());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scratchb.settings_audit WHERE area = 'channel.billing'", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.settings_audit WHERE area = 'channel.billing' AND changed_by = ?",
                Integer.class, adminB.id())).isZero();
    }

    @Test
    void eachTenantBindsItsOwnTemplateNames() {
        // A has bound a booking template, B has not: B keeps the default and does not inherit A's name
        TenantContext.runAs(TENANT_A, () -> templateBindings.save(adminA, "BOOKING_CONFIRMATION", "clinic_a_booked"));
        assertThat(TenantContext.callAs(TENANT_A, () -> templateBindings.name(Purpose.BOOKING_CONFIRMATION))).isEqualTo("clinic_a_booked");
        assertThat(TenantContext.callAs(TENANT_B, () -> templateBindings.name(Purpose.BOOKING_CONFIRMATION))).isEqualTo("rn_appointment_confirmed");

        // B binds its own names, for the same message and for the recovery code
        TenantContext.runAs(TENANT_B, () -> templateBindings.save(adminB, "BOOKING_CONFIRMATION", "clinic_b_booked"));
        TenantContext.runAs(TENANT_B, () -> templateBindings.save(adminB, "PASSWORD_RECOVERY", "b_recovery_code"));
        assertThat(TenantContext.callAs(TENANT_A, () -> templateBindings.name(Purpose.BOOKING_CONFIRMATION))).isEqualTo("clinic_a_booked");
        assertThat(TenantContext.callAs(TENANT_B, () -> templateBindings.name(Purpose.BOOKING_CONFIRMATION))).isEqualTo("clinic_b_booked");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.template_binding", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scratchb.template_binding", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.template_binding WHERE updated_by = ?", Integer.class, adminB.id())).isZero();

        // The forgot-password code goes out with the name of the tenant the user belongs to
        WhatsAppClient client = mock(WhatsAppClient.class);
        SendingNumber sending = mock(SendingNumber.class);
        when(sending.forTenant()).thenReturn("pnid-test");
        WhatsAppRecoveryCodeSender sender = new WhatsAppRecoveryCodeSender(client, sending, templateBindings, "en", true);
        sender.send(TENANT_A, "919900000001", "111111");
        sender.send(TENANT_B, "919900000002", "222222");
        verify(client).sendAuthenticationTemplate("pnid-test", "919900000001", "verify_password_recovery", "en", "111111", true);
        verify(client).sendAuthenticationTemplate("pnid-test", "919900000002", "b_recovery_code", "en", "222222", true);

        // B's admin changing a name is logged in B's schema only
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scratchb.settings_audit WHERE area = 'channel.template_binding'", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.settings_audit WHERE area = 'channel.template_binding' AND changed_by = ?",
                Integer.class, adminB.id())).isZero();
    }

    @Test
    void eachTenantKeepsItsOwnBusinessHours() {
        Instant sat15 = Instant.parse("2026-12-05T09:30:00Z");   // Saturday 15:00 IST
        Instant mon11 = Instant.parse("2026-12-07T05:30:00Z");   // Monday 11:00 IST
        Instant sun11 = Instant.parse("2026-12-06T05:30:00Z");   // Sunday 11:00 IST

        // A new tenant starts with Monday to Saturday 10:00 to 19:00, the hours every tenant had before they were a table
        assertThat(TenantContext.callAs(TENANT_B, () -> hoursService.view()).text()).isEqualTo("Mon to Sat, 10:00 AM to 7:00 PM IST");

        // A closes early on Saturday: Saturday 15:00 is closed for A and still open for B
        TenantContext.runAs(TENANT_A, () -> hoursService.save(adminA, hoursWith(new BusinessHoursService.Day(6, "10:00", "14:00"))));
        assertThat(TenantContext.callAs(TENANT_A, () -> hours.isOpen(sat15))).isFalse();
        assertThat(TenantContext.callAs(TENANT_B, () -> hours.isOpen(sat15))).isTrue();

        // B opens on Sunday and closes on Monday: A does not follow, and each tenant's next opening is its own
        TenantContext.runAs(TENANT_B, () -> hoursService.save(adminB, hoursWith(new BusinessHoursService.Day(7, "09:00", "13:00"),
                new BusinessHoursService.Day(1, null, null))));
        assertThat(TenantContext.callAs(TENANT_B, () -> hours.isOpen(sun11))).isTrue();
        assertThat(TenantContext.callAs(TENANT_A, () -> hours.isOpen(sun11))).isFalse();
        assertThat(TenantContext.callAs(TENANT_B, () -> hours.isOpen(mon11))).isFalse();
        assertThat(TenantContext.callAs(TENANT_A, () -> hours.isOpen(mon11))).isTrue();
        // Saturday 15:00 IST: A reopens Monday 10:00 IST, B (open Saturday until 19:00) is open now so its SLA runs from now
        assertThat(TenantContext.callAs(TENANT_A, () -> hours.slaDeadline(sat15))).isEqualTo(Instant.parse("2026-12-07T04:35:00Z"));
        assertThat(TenantContext.callAs(TENANT_B, () -> hours.slaDeadline(sat15))).isEqualTo(sat15.plusSeconds(300));

        // What the customer is told on WhatsApp after hours is the tenant's own wording
        assertThat(TenantContext.callAs(TENANT_A, () -> hoursService.view()).text())
                .isEqualTo("Mon to Fri, 10:00 AM to 7:00 PM; Sat, 10:00 AM to 2:00 PM IST");
        assertThat(TenantContext.callAs(TENANT_B, () -> hoursService.view()).text())
                .isEqualTo("Tue to Sat, 10:00 AM to 7:00 PM; Sun, 9:00 AM to 1:00 PM IST");

        // Each change sits in its own schema and its own audit
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.settings_audit WHERE area = 'business_hours' AND changed_by = ?",
                Integer.class, adminA.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.settings_audit WHERE area = 'business_hours' AND changed_by = ?",
                Integer.class, adminB.id())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scratchb.settings_audit WHERE area = 'business_hours' AND changed_by = ?",
                Integer.class, adminB.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.business_hours WHERE updated_by = ?", Integer.class, adminB.id())).isZero();
    }

    /** The default week with the given days replaced */
    private static BusinessHoursService.SaveRequest hoursWith(BusinessHoursService.Day... replace) {
        List<BusinessHoursService.Day> days = new java.util.ArrayList<>();
        for (int d = 1; d <= 7; d++) {
            days.add(d == 7 ? new BusinessHoursService.Day(7, null, null) : new BusinessHoursService.Day(d, "10:00", "19:00"));
        }
        for (BusinessHoursService.Day r : replace) {
            days.set(r.dayOfWeek() - 1, r);
        }
        return new BusinessHoursService.SaveRequest(days);
    }

    @Test
    void theSavedValuesOfOneTenantNeverAppearInTheOthersSchema() {
        saveBoth();

        List<String> a = jdbc.queryForList("SELECT value_enc FROM acmedata.channel_secret", String.class);
        List<String> b = jdbc.queryForList("SELECT value_enc FROM scratchb.channel_secret", String.class);
        assertThat(a).doesNotContainAnyElementsOf(b);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scratchb.settings_audit WHERE area = 'whatsapp.app'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT count(*) AS n FROM acmedata.settings_audit WHERE area = 'whatsapp.app' AND changed_by = ?", adminB.id()))
                .containsEntry("n", 0L);
    }

    /** Each tenant's Exotel URL secret opens its own calls and no other tenant's (B5: Exotel per tenant) */
    @Test
    void eachTenantsExotelUrlSecretOpensOnlyItsOwnCalls() {
        String secretA = urlSecretOf(TENANT_A, adminA);
        String secretB = urlSecretOf(TENANT_B, adminB);

        assertThat(exotelGuard.allowed(TENANT_A, secretA)).isTrue();
        assertThat(exotelGuard.allowed(TENANT_B, secretB)).isTrue();
        assertThat(exotelGuard.allowed(TENANT_A, secretB)).isFalse();
        assertThat(exotelGuard.allowed(TENANT_B, secretA)).isFalse();
    }

    /** An ExoPhone is saved in the tenant's own schema, and another tenant cannot take it over (B5: Exotel per tenant) */
    @Test
    void anExophoneSavedByOneTenantCannotBeClaimedByTheOther() {
        TenantContext.runAs(TENANT_A, () -> exotelSettings.addExophone(adminA, EXOPHONE_A, "Acme line", null));

        assertThatThrownBy(() -> TenantContext.runAs(TENANT_B, () -> exotelSettings.addExophone(adminB, EXOPHONE_A, "Beta line", null)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("exophone_owned_elsewhere"));
        assertThat(jdbc.queryForObject("SELECT tenant_id FROM common.channel_number WHERE provider = 'EXOTEL' AND external_id = ?",
                String.class, digitsOf(EXOPHONE_A))).isEqualTo(TENANT_A);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scratchb.exotel_config WHERE exophone = ?", Integer.class, EXOPHONE_A)).isZero();

        TenantContext.runAs(TENANT_B, () -> exotelSettings.addExophone(adminB, EXOPHONE_B, "Beta line", null));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scratchb.exotel_config WHERE exophone = ?", Integer.class, EXOPHONE_B)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.exotel_config WHERE exophone = ?", Integer.class, EXOPHONE_B)).isZero();
    }

    /** B cannot connect A's WhatsApp number, even with its own admin and token (B5: number claim) */
    @Test
    void aTenantCannotConnectAnotherTenantsWhatsAppNumber() {
        assertThatThrownBy(() -> TenantContext.runAs(TENANT_B,
                () -> numbers.save(adminB, new NumberRequest(PNID_A, "1000000000002", "beta-token-0123456789abcdefghij", null))))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("number_owned_elsewhere"));
        assertThat(jdbc.queryForObject("SELECT tenant_id FROM common.channel_number WHERE provider = 'WHATSAPP' AND external_id = ?",
                String.class, PNID_A)).isEqualTo(TENANT_A);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scratchb.whatsapp_config WHERE phone_number_id = ?", Integer.class, PNID_A)).isZero();
    }

    /** A failing tenant's scheduled job does not stop the other tenant's, whichever order they run in (B5: schedulers) */
    @Test
    void oneTenantsFailingJobDoesNotStopTheOther() {
        for (String failing : List.of(TENANT_A, TENANT_B)) {
            List<String> ran = new ArrayList<>();
            tenantJobs.forEachSchool("b5-failure-check", tenantId -> {
                if (tenantId.equals(failing)) {
                    throw new IllegalStateException("simulated failure for " + failing);
                }
                ran.add(tenantId);
            });
            String other = failing.equals(TENANT_A) ? TENANT_B : TENANT_A;
            assertThat(ran).as("when %s fails", failing).contains(other).doesNotContain(failing);
        }
    }

    /** Rotates the tenant's Exotel URL secret and returns it (the ?k= of its connect URL) */
    private String urlSecretOf(String tenant, UserRef admin) {
        // The URLs are built from the operator's public address (common.platform_setting), which the test sets
        jdbc.update("INSERT INTO common.platform_setting (name, value) VALUES ('public_url', 'https://crm.example.test/') "
                + "ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value");
        settings.invalidate();
        String connectUrl = TenantContext.callAs(tenant, () -> exotelSettings.rotateSecret(admin)).connectUrl();
        settings.invalidate();
        return connectUrl.substring(connectUrl.indexOf("?k=") + 3);
    }

    /** The sign-in logo is stored in each tenant's own schema: tenant A's logo never shows for tenant B */
    @Test
    void aSignInLogoBelongsToItsTenantOnly() {
        UUID admin = UUID.randomUUID();
        org.springframework.mock.web.MockMultipartFile logo = new org.springframework.mock.web.MockMultipartFile(
                "file", "logo.png", "image/png", pngSignature(1024));
        TenantContext.runAs(TENANT_A, () -> logos.upload(new UserRef(admin, "ADMIN"), logo));
        try {
            assertThat(logos.logo(TENANT_A)).isPresent();
            assertThat(logos.logo(TENANT_B)).isEmpty();
        } finally {
            TenantContext.runAs(TENANT_A, () -> logos.remove(new UserRef(admin, "ADMIN")));
        }
    }

    /** A file that starts with the PNG signature, of the given size: enough for the upload check */
    private static byte[] pngSignature(int size) {
        byte[] bytes = new byte[size];
        byte[] signature = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
        System.arraycopy(signature, 0, bytes, 0, signature.length);
        return bytes;
    }

    private static String digitsOf(String phone) {
        return phone.replaceAll("[^0-9]", "");
    }
}
