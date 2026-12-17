package com.kvs.crm.auth;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.auth.service.UserAdminService.NewUser;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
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

import static com.kvs.crm.routing.RoutingFixtures.MANAGER;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;

/** Each user's own theme (docs/plans/13-themes.md, phase 3), over real HTTP */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class UserThemeIT {

    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");

    @Autowired UserAdminService users;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate rest;

    @BeforeEach
    void removeEarlierTestUsers() {
        String newUsers = "(SELECT id FROM common.users WHERE email LIKE 'new-theme-%@acme.example.test')";
        jdbc.update("DELETE FROM acmedata.user_audit WHERE target_id IN " + newUsers + " OR actor_id IN " + newUsers);
        jdbc.update("DELETE FROM acmedata.user_branch WHERE user_id IN " + newUsers);
        jdbc.update("DELETE FROM acmedata.rep_profile WHERE user_id IN " + newUsers);
        jdbc.update("DELETE FROM common.users WHERE email LIKE 'new-theme-%@acme.example.test'");
    }

    private NewUser addRep(String email) {
        return TenantContext.callAs(TENANT, () -> users.addUser(MANAGER_USER, "Theme Rep", email, null, "REP", 20, 5, "1.00", null));
    }

    private ResponseEntity<String> call(HttpMethod method, String path, String token, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(path, method, new HttpEntity<>(body, headers), String.class);
    }

    @Test
    void aNewUserFollowsTheDeviceAndCanPickATheme() {
        NewUser added = addRep("new-theme-1@acme.example.test");
        // Allowed even before the temporary password is changed, so the choose-a-password screen can use it
        String token = auth.login("new-theme-1@acme.example.test", added.temporaryPassword()).accessToken();
        assertThat(call(HttpMethod.GET, "/api/v1/auth/me", token, null).getBody()).contains("\"theme\":\"system\"");

        ResponseEntity<String> saved = call(HttpMethod.PUT, "/api/v1/auth/theme", token, "{\"theme\":\"cosmic-light\"}");
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(call(HttpMethod.GET, "/api/v1/auth/me", token, null).getBody()).contains("\"theme\":\"cosmic-light\"");

        // The Raghavan brand theme (docs/brand/raghavan-brand-guide.md), allowed by the users_theme_check of release 2.13
        assertThat(call(HttpMethod.PUT, "/api/v1/auth/theme", token, "{\"theme\":\"raghavan\"}").getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(call(HttpMethod.GET, "/api/v1/auth/me", token, null).getBody()).contains("\"theme\":\"raghavan\"");
    }

    @Test
    void anUnknownThemeIsRefused() {
        NewUser added = addRep("new-theme-2@acme.example.test");
        String token = auth.login("new-theme-2@acme.example.test", added.temporaryPassword()).accessToken();

        ResponseEntity<String> refused = call(HttpMethod.PUT, "/api/v1/auth/theme", token, "{\"theme\":\"night\"}");
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refused.getBody()).contains("unknown_theme");
        // Indigo is removed (16 Dec 2026): it is refused like any unknown theme
        assertThat(call(HttpMethod.PUT, "/api/v1/auth/theme", token, "{\"theme\":\"indigo\"}").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(jdbc.queryForObject("SELECT theme FROM common.users WHERE id = ?", String.class, added.userId())).isEqualTo("system");
    }

    @Test
    void aThemeChangesOnlyTheCallersOwnAccount() {
        NewUser one = addRep("new-theme-3@acme.example.test");
        NewUser two = addRep("new-theme-4@acme.example.test");
        String token = auth.login("new-theme-3@acme.example.test", one.temporaryPassword()).accessToken();

        call(HttpMethod.PUT, "/api/v1/auth/theme", token, "{\"theme\":\"teal\"}");

        assertThat(jdbc.queryForObject("SELECT theme FROM common.users WHERE id = ?", String.class, one.userId())).isEqualTo("teal");
        assertThat(jdbc.queryForObject("SELECT theme FROM common.users WHERE id = ?", String.class, two.userId())).isEqualTo("system");
    }
}
