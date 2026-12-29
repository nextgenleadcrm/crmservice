package com.kvs.crm.ai.booking;

import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.channel.service.SettingsRateLimiter;
import com.kvs.crm.TestClockConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The admin's switch for the agent's booking (docs/plans/21-ai-agents.md, booking): managers read it, only admins change it,
 * a missing value is refused, and every change is audited. No row means off.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class AgentBookingSettingIT {

    @Autowired TestRestTemplate rest;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired SettingsRateLimiter limiter;

    @BeforeEach
    void setUp() {
        clean();
    }

    @AfterEach
    void tearDown() {
        clean();
    }

    private void clean() {
        jdbc.update("DELETE FROM acmedata.tenant_setting WHERE name = 'ai_booking_enabled'");
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'ai.booking'");
        limiter.reset();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ResponseEntity<Map<String, Object>> call(String who, HttpMethod method, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(auth.login(who, "Password@123").accessToken());
        headers.setContentType(MediaType.APPLICATION_JSON);
        return (ResponseEntity) rest.exchange("/api/v1/ai/booking", method, new HttpEntity<>(body, headers), Map.class);
    }

    private String storedValue() {
        return jdbc.queryForList("SELECT value FROM acmedata.tenant_setting WHERE name = 'ai_booking_enabled'", String.class)
                .stream().findFirst().orElse(null);
    }

    @Test
    void noRowMeansOffAndAManagerCanRead() {
        ResponseEntity<Map<String, Object>> r = call("manager@test", HttpMethod.GET, null);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getBody()).containsEntry("enabled", false);
    }

    @Test
    void anAdminTurnsItOnAndOffAndEveryChangeIsAudited() {
        ResponseEntity<Map<String, Object>> on = call("admin@test", HttpMethod.PUT, Map.of("enabled", true));
        assertThat(on.getStatusCode().value()).isEqualTo(200);
        assertThat(on.getBody()).containsEntry("enabled", true);
        assertThat(storedValue()).isEqualTo("true");
        assertThat(call("manager@test", HttpMethod.GET, null).getBody()).containsEntry("enabled", true);

        ResponseEntity<Map<String, Object>> off = call("admin@test", HttpMethod.PUT, Map.of("enabled", false));
        assertThat(off.getBody()).containsEntry("enabled", false);
        assertThat(storedValue()).isEqualTo("false");

        Integer audits = jdbc.queryForObject("SELECT count(*) FROM acmedata.settings_audit WHERE area = 'ai.booking'", Integer.class);
        assertThat(audits).isEqualTo(2);
    }

    @Test
    void aRepCanNeitherReadNorChange() {
        assertThat(call("rep1@test", HttpMethod.GET, null).getStatusCode().value()).isEqualTo(403);
        assertThat(call("rep1@test", HttpMethod.PUT, Map.of("enabled", true)).getStatusCode().value()).isEqualTo(403);
        assertThat(storedValue()).isNull();
    }

    @Test
    void aMissingValueIsRefused() {
        ResponseEntity<Map<String, Object>> r = call("admin@test", HttpMethod.PUT, Map.of());
        assertThat(r.getStatusCode().value()).isEqualTo(400);
        assertThat(r.getBody()).containsEntry("error", "booking_enabled_required");
        assertThat(storedValue()).isNull();
    }
}
