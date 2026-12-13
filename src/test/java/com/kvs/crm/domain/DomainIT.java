package com.kvs.crm.domain;

import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.RecoveryCodeSender;
import com.kvs.crm.routing.RoutingFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Tenant addresses over HTTP (docs/plans/25-multi-domain.md, §4.3, §5 and §8), with host check {@code enforce}. The hosts are set on
 * the request (MockMvc), since a plain HTTP client can't send a Host header. The dev tenant (acme) gets two test names, a primary
 * and a removed one; the platform host is set in platform_setting, and removed afterwards.
 */
@SpringBootTest(properties = "crm.domains.host-check=enforce")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DomainIT {

    static final String TENANT = RoutingFixtures.TENANT;
    static final String PRIMARY = "p25-acme.example.test";
    static final String REMOVED = "p25-old.example.test";
    static final String PLATFORM = "p25-platform.example.test";
    static final String INTERNAL = "crmservice:8100";
    static final String PASSWORD = "dev-only-password";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired DomainDirectory directory;
    @Autowired AuthService auth;
    @MockBean RecoveryCodeSender sender;

    @BeforeEach
    void rows() {
        removeRows();
        jdbc.update("UPDATE common.tenant_domain SET is_primary = false WHERE tenant_id = ? AND is_primary", TENANT);
        jdbc.update("INSERT INTO common.tenant_domain (domain, tenant_id, is_primary, status) VALUES (?, ?, true, 'ACTIVE')", PRIMARY, TENANT);
        jdbc.update("INSERT INTO common.tenant_domain (domain, tenant_id, is_primary, status, removed_at) VALUES (?, ?, false, 'REMOVED', now())",
                REMOVED, TENANT);
        jdbc.update("INSERT INTO common.platform_setting (name, value) VALUES ('public_url', ?) ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value",
                "https://" + PLATFORM);
        directory.refresh();
    }

    @AfterEach
    void cleanUp() {
        removeRows();
        jdbc.update("UPDATE common.tenant_domain SET is_primary = true WHERE tenant_id = ? AND domain = 'acme.localhost'", TENANT);
        jdbc.update("DELETE FROM common.platform_setting WHERE name = 'public_url'");
        directory.refresh();
    }

    private void removeRows() {
        jdbc.update("DELETE FROM common.tenant_domain WHERE domain LIKE 'p25-%'");
    }

    private static RequestPostProcessor host(String name) {
        return request -> {
            request.setServerName(name);
            return request;
        };
    }

    private MvcResult tlsAllowed(String domain, String hostHeader) throws Exception {
        MockHttpServletRequestBuilder req = get("/api/v1/auth/tls-allowed").param("domain", domain);
        if (hostHeader != null) {
            req.header("Host", hostHeader);
        }
        return mvc.perform(req).andReturn();
    }

    @Test
    void caddyIsAllowedOnlyActiveNamesAndOnlyFromTheInternalHost() throws Exception {
        assertThat(tlsAllowed(PRIMARY, INTERNAL).getResponse().getStatus()).isEqualTo(200);
        assertThat(tlsAllowed(REMOVED, INTERNAL).getResponse().getStatus()).isEqualTo(404);
        assertThat(tlsAllowed("p25-unknown.example.test", INTERNAL).getResponse().getStatus()).isEqualTo(404);
        assertThat(tlsAllowed(PRIMARY, null).getResponse().getStatus()).isEqualTo(404);
        assertThat(tlsAllowed(PRIMARY, "crm.example.test").getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    void brandingNamesTheTenantOnItsDomainAndTheProductOnThePlatformHost() throws Exception {
        String tenantName = jdbc.queryForObject("SELECT display_name FROM common.tenant_schemas WHERE tenant_id = ?", String.class, TENANT);
        MvcResult tenant = mvc.perform(get("/api/v1/auth/branding").with(host(PRIMARY))).andReturn();
        assertThat(tenant.getResponse().getStatus()).isEqualTo(200);
        assertThat(tenant.getResponse().getContentAsString()).contains("\"name\":\"" + tenantName + "\"").contains("\"platform\":false");

        MvcResult platform = mvc.perform(get("/api/v1/auth/branding").with(host(PLATFORM))).andReturn();
        assertThat(platform.getResponse().getContentAsString()).contains("\"name\":\"Lead Desk\"").contains("\"platform\":true");

        assertThat(mvc.perform(get("/api/v1/auth/branding").with(host("nowhere.example.test"))).andReturn().getResponse().getStatus())
                .isEqualTo(404);
    }

    @Test
    void signInWorksOnTheTenantsOwnDomainAndIsRefusedOnAnotherTenantsOrThePlatformHost() throws Exception {
        String body = "{\"email\":\"manager@acme.example.test\",\"password\":\"" + PASSWORD + "\"}";

        assertThat(mvc.perform(post("/api/v1/auth/login").contentType("application/json").content(body).with(host(PRIMARY)))
                .andReturn().getResponse().getStatus()).isEqualTo(200);

        // The acme account has an ACTIVE domain, so the platform host refuses it, and says where to sign in
        MvcResult onPlatform = mvc.perform(post("/api/v1/auth/login").contentType("application/json").content(body).with(host(PLATFORM)))
                .andReturn();
        assertThat(onPlatform.getResponse().getStatus()).isEqualTo(403);
        assertThat(onPlatform.getResponse().getContentAsString()).contains("wrong_domain").contains("https://" + PRIMARY);

        // A wrong password gets the same answer on every host, and never reveals the address
        MvcResult wrongPassword = mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                .content("{\"email\":\"manager@acme.example.test\",\"password\":\"not-it\"}").with(host(PLATFORM))).andReturn();
        assertThat(wrongPassword.getResponse().getStatus()).isEqualTo(401);
        assertThat(wrongPassword.getResponse().getContentAsString()).contains("invalid_credentials").doesNotContain(PRIMARY);

        assertThat(mvc.perform(post("/api/v1/auth/login").contentType("application/json").content(body).with(host("nowhere.example.test")))
                .andReturn().getResponse().getStatus()).isEqualTo(403);
    }

    @Test
    void recoveryOnAnotherHostSendsNoCodeAndOnItsOwnDomainDoes() throws Exception {
        UUID manager = jdbc.queryForObject("SELECT id FROM common.users WHERE email = ?", UUID.class, "manager@acme.example.test");
        jdbc.update("DELETE FROM common.password_recovery WHERE user_id = ?", manager);
        String body = "{\"identifier\":\"manager@acme.example.test\"}";
        String path = "/api/v1/auth/password-recovery/request";

        // The same answer on a wrong or unknown host, and no code is made or sent
        mvc.perform(post(path).contentType("application/json").content(body).with(host(PLATFORM))).andExpect(status().isAccepted());
        mvc.perform(post(path).contentType("application/json").content(body).with(host("nowhere.example.test"))).andExpect(status().isAccepted());
        assertThat(recoveryCodes(manager)).isZero();

        mvc.perform(post(path).contentType("application/json").content(body).with(host(PRIMARY))).andExpect(status().isAccepted());
        assertThat(recoveryCodes(manager)).isEqualTo(1);
        jdbc.update("DELETE FROM common.password_recovery WHERE user_id = ?", manager);
    }

    private int recoveryCodes(UUID user) {
        return jdbc.queryForObject("SELECT count(*) FROM common.password_recovery WHERE user_id = ?", Integer.class, user);
    }

    @Test
    void settingsAndTheAddUserAnswerCarryTheTenantsSignInAddress() throws Exception {
        String bearer = "Bearer " + auth.login("admin@test", "Password@123", PRIMARY).accessToken();

        MvcResult overview = mvc.perform(get("/api/v1/channel/settings/whatsapp").header("Authorization", bearer).with(host(PRIMARY)))
                .andReturn();
        assertThat(overview.getResponse().getStatus()).isEqualTo(200);
        assertThat(overview.getResponse().getContentAsString()).contains("\"signInAddress\":\"https://" + PRIMARY + "\"");

        String newUser = "{\"name\":\"Domain Rep\",\"email\":\"new-domain-1@acme.example.test\",\"phone\":null,\"role\":\"REP\","
                + "\"maxActiveLeads\":20,\"maxNewPerHour\":5,\"weight\":\"1.00\",\"branchIds\":null}";
        try {
            MvcResult added = mvc.perform(post("/api/v1/users").contentType("application/json").content(newUser)
                    .header("Authorization", bearer).with(host(PRIMARY))).andReturn();
            assertThat(added.getResponse().getStatus()).isEqualTo(201);
            assertThat(added.getResponse().getContentAsString()).contains("\"signInAddress\":\"https://" + PRIMARY + "\"");
        } finally {
            String users = "(SELECT id FROM common.users WHERE email LIKE 'new-domain-%@acme.example.test')";
            jdbc.update("DELETE FROM acmedata.user_audit WHERE target_id IN " + users + " OR actor_id IN " + users);
            jdbc.update("DELETE FROM acmedata.user_branch WHERE user_id IN " + users);
            jdbc.update("DELETE FROM acmedata.rep_profile WHERE user_id IN " + users);
            jdbc.update("DELETE FROM common.users WHERE email LIKE 'new-domain-%@acme.example.test'");
        }
    }

    @Test
    void aSignedInRequestIsRefusedOnAnotherHostAndAllowedOnItsOwn() throws Exception {
        String token = auth.login("manager@acme.example.test", PASSWORD, PRIMARY).accessToken();
        MockHttpServletRequestBuilder me = get("/api/v1/auth/me").header("Authorization", "Bearer " + token);

        assertThat(mvc.perform(me.with(host(PRIMARY))).andReturn().getResponse().getStatus()).isEqualTo(200);
        MvcResult other = mvc.perform(me.with(host(PLATFORM))).andReturn();
        assertThat(other.getResponse().getStatus()).isEqualTo(403);
        assertThat(other.getResponse().getContentAsString()).contains("wrong_domain");
        assertThat(mvc.perform(me.with(host("nowhere.example.test"))).andReturn().getResponse().getStatus()).isEqualTo(403);
    }
}
