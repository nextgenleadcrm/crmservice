package com.kvs.crm.domain;

import com.kvs.crm.auth.service.AuthService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

/**
 * The sign-in logo over HTTP (docs/plans/25-multi-domain.md, §5.2, phase 3). The acme tenant's primary address serves its logo;
 * the platform host and unknown hosts never do; only an admin may change it; a bad file is refused.
 */
@SpringBootTest(properties = "crm.domains.host-check=enforce")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BrandLogoIT {

    static final String TENANT = com.kvs.crm.routing.RoutingFixtures.TENANT;
    static final String PRIMARY = "p25-logo-acme.example.test";
    static final String PLATFORM = "p25-logo-platform.example.test";
    static final String PASSWORD = "dev-only-password";
    static final byte[] PNG = pngOfSize(1024);

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired DomainDirectory directory;
    @Autowired AuthService auth;

    @BeforeEach
    void rows() {
        jdbc.update("DELETE FROM common.tenant_domain WHERE domain LIKE 'p25-logo-%'");
        jdbc.update("UPDATE common.tenant_domain SET is_primary = false WHERE tenant_id = ? AND is_primary", TENANT);
        jdbc.update("INSERT INTO common.tenant_domain (domain, tenant_id, is_primary, status) VALUES (?, ?, true, 'ACTIVE')", PRIMARY, TENANT);
        jdbc.update("INSERT INTO common.platform_setting (name, value) VALUES ('public_url', ?) ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value",
                "https://" + PLATFORM);
        directory.refresh();
        removeLogo();
    }

    @AfterEach
    void cleanUp() {
        removeLogo();
        jdbc.update("DELETE FROM common.tenant_domain WHERE domain LIKE 'p25-logo-%'");
        jdbc.update("UPDATE common.tenant_domain SET is_primary = true WHERE tenant_id = ? AND domain = 'acme.localhost'", TENANT);
        jdbc.update("DELETE FROM common.platform_setting WHERE name = 'public_url'");
        directory.refresh();
    }

    private void removeLogo() {
        jdbc.update("DELETE FROM acmedata.tenant_setting WHERE name = 'brand_logo_key'");
    }

    private static RequestPostProcessor host(String name) {
        return request -> {
            request.setServerName(name);
            return request;
        };
    }

    private String adminBearer() {
        return "Bearer " + auth.login("admin@test", "Password@123", PRIMARY).accessToken();
    }

    private MvcResult upload(String bearer, String host, String fileName, String contentType, byte[] bytes) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", fileName, contentType, bytes);
        return mvc.perform(multipart("/api/v1/auth/brand/logo").file(file).header("Authorization", bearer).with(host(host))).andReturn();
    }

    private MvcResult readLogo(String host, String query) throws Exception {
        MockHttpServletRequestBuilder req = get("/api/v1/auth/branding/logo" + (query == null ? "" : query));
        return mvc.perform(req.with(host(host))).andReturn();
    }

    @Test
    void anAdminsLogoIsServedOnTheTenantsOwnAddressOnlyAndBrandingLinksIt() throws Exception {
        MvcResult up = upload(adminBearer(), PRIMARY, "logo.png", "image/png", PNG);
        assertThat(up.getResponse().getStatus()).isEqualTo(204);

        MvcResult branding = mvc.perform(get("/api/v1/auth/branding").with(host(PRIMARY))).andReturn();
        assertThat(branding.getResponse().getContentAsString()).contains("\"logo\":\"/crmservice/api/v1/auth/branding/logo?v=");

        MvcResult served = readLogo(PRIMARY, null);
        assertThat(served.getResponse().getStatus()).isEqualTo(200);
        assertThat(served.getResponse().getContentType()).isEqualTo("image/png");
        assertThat(served.getResponse().getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(served.getResponse().getContentAsByteArray()).isEqualTo(PNG);

        // No sign-in needed for the logo, and the platform host and unknown hosts never show a tenant's logo
        assertThat(readLogo(PLATFORM, null).getResponse().getStatus()).isEqualTo(404);
        assertThat(readLogo("nowhere.example.test", null).getResponse().getStatus()).isEqualTo(404);
        // A query string cannot choose the tenant: the host alone decides
        assertThat(readLogo(PLATFORM, "?tenant=" + TENANT).getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    void theSignedInTenantCanSeeItsOwnLogoButNotWithoutSignIn() throws Exception {
        upload(adminBearer(), PRIMARY, "logo.png", "image/png", PNG);
        MvcResult own = mvc.perform(get("/api/v1/auth/brand/logo").header("Authorization", adminBearer()).with(host(PRIMARY)))
                .andReturn();
        assertThat(own.getResponse().getStatus()).isEqualTo(200);
        assertThat(own.getResponse().getContentAsByteArray()).isEqualTo(PNG);
        assertThat(mvc.perform(get("/api/v1/auth/brand/logo").with(host(PRIMARY))).andReturn().getResponse().getStatus())
                .isEqualTo(401);
    }

    @Test
    void removingTheLogoTakesItAway() throws Exception {
        upload(adminBearer(), PRIMARY, "logo.png", "image/png", PNG);
        MvcResult removed = mvc.perform(delete("/api/v1/auth/brand/logo").header("Authorization", adminBearer()).with(host(PRIMARY)))
                .andReturn();
        assertThat(removed.getResponse().getStatus()).isEqualTo(204);
        assertThat(readLogo(PRIMARY, null).getResponse().getStatus()).isEqualTo(404);
        assertThat(mvc.perform(get("/api/v1/auth/branding").with(host(PRIMARY))).andReturn().getResponse().getContentAsString())
                .contains("\"logo\":null");
    }

    @Test
    void aManagerCannotChangeTheLogo() throws Exception {
        String manager = "Bearer " + auth.login("manager@acme.example.test", PASSWORD, PRIMARY).accessToken();
        assertThat(upload(manager, PRIMARY, "logo.png", "image/png", PNG).getResponse().getStatus()).isEqualTo(403);
        assertThat(readLogo(PRIMARY, null).getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    void aFileThatIsNotAPngOrJpegOrIsTooBigIsRefused() throws Exception {
        String admin = adminBearer();
        MvcResult notImage = upload(admin, PRIMARY, "logo.png", "image/png", "<svg onload=alert(1)>".getBytes());
        assertThat(notImage.getResponse().getStatus()).isEqualTo(400);
        assertThat(notImage.getResponse().getContentAsString()).contains("bad_logo");

        MvcResult tooBig = upload(admin, PRIMARY, "logo.png", "image/png", pngOfSize(201 * 1024));
        assertThat(tooBig.getResponse().getStatus()).isEqualTo(400);
        assertThat(readLogo(PRIMARY, null).getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    void aReplacedLogoGetsANewVersion() throws Exception {
        String admin = adminBearer();
        upload(admin, PRIMARY, "logo.png", "image/png", PNG);
        String first = mvc.perform(get("/api/v1/auth/branding").with(host(PRIMARY))).andReturn().getResponse().getContentAsString();
        upload(admin, PRIMARY, "logo.png", "image/png", pngOfSize(2048));
        String second = mvc.perform(get("/api/v1/auth/branding").with(host(PRIMARY))).andReturn().getResponse().getContentAsString();
        assertThat(second).isNotEqualTo(first);
    }

    /** A file that starts with the PNG signature and is the given size */
    static byte[] pngOfSize(int size) {
        byte[] bytes = new byte[size];
        byte[] signature = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
        System.arraycopy(signature, 0, bytes, 0, signature.length);
        return bytes;
    }
}
