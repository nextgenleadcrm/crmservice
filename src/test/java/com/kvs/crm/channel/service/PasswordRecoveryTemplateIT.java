package com.kvs.crm.channel.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.routing.RoutingFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The password-recovery draft made when a WhatsApp account is first connected: one row, a draft, Authentication, English,
 * and a second call changes nothing. Runs against wacrm_test and removes the rows it makes.
 */
@SpringBootTest
@ActiveProfiles("test")
class PasswordRecoveryTemplateIT {

    static final String TENANT = RoutingFixtures.TENANT;
    static final String WABA = "200000000000095";

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @AfterEach
    void removeRows() {
        TenantContext.runAs(TENANT, () -> jdbc.update("DELETE FROM whatsapp_template WHERE waba_id = ?", WABA));
    }

    @Test
    void firstConnectionMakesOneDraftAndASecondCallChangesNothing() {
        TenantContext.runAs(TENANT, () -> {
            PasswordRecoveryTemplate.seedDraft(jdbc, json, TENANT, WABA, null, Instant.parse("2027-01-01T10:00:00Z"));
            PasswordRecoveryTemplate.seedDraft(jdbc, json, TENANT, WABA, null, Instant.parse("2027-01-02T10:00:00Z"));

            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT name, language, category, status, enabled, body, footer_text, auth_options::text AS auth "
                            + "FROM whatsapp_template WHERE waba_id = ?", WABA);
            assertThat(rows).hasSize(1);
            Map<String, Object> row = rows.get(0);
            assertThat(row.get("name")).isEqualTo("verify_password_recovery");
            assertThat(row.get("language")).isEqualTo("en");
            assertThat(row.get("category")).isEqualTo("AUTHENTICATION");
            assertThat(row.get("status")).isEqualTo("DRAFT");
            assertThat(row.get("enabled")).isEqualTo(true);
            assertThat(row.get("body")).isEqualTo("{{1}} is your verification code. For your security, do not share this code.");
            assertThat(row.get("footer_text")).isEqualTo("This code expires in 10 minutes.");

            JsonNode auth = readJson((String) row.get("auth"));
            assertThat(auth.get("otpType").asText()).isEqualTo("COPY_CODE");
            assertThat(auth.get("expiryMinutes").asInt()).isEqualTo(10);
            assertThat(auth.get("securityNote").asBoolean()).isTrue();
        });
    }

    @Test
    void anExistingTemplateWithTheSameNameIsKept() {
        TenantContext.runAs(TENANT, () -> {
            jdbc.update("INSERT INTO whatsapp_template (tenant_id, waba_id, name, language, category, body, status) "
                    + "VALUES (?, ?, 'verify_password_recovery', 'en', 'AUTHENTICATION', 'Tenant wording {{1}}', 'APPROVED')", TENANT, WABA);

            PasswordRecoveryTemplate.seedDraft(jdbc, json, TENANT, WABA, null, Instant.parse("2027-01-01T10:00:00Z"));

            String status = jdbc.queryForObject("SELECT status FROM whatsapp_template WHERE waba_id = ?", String.class, WABA);
            String body = jdbc.queryForObject("SELECT body FROM whatsapp_template WHERE waba_id = ?", String.class, WABA);
            assertThat(status).isEqualTo("APPROVED");
            assertThat(body).isEqualTo("Tenant wording {{1}}");
        });
    }

    private JsonNode readJson(String text) {
        try {
            return json.readTree(text);
        } catch (Exception e) {
            throw new AssertionError("auth_options is not JSON: " + text, e);
        }
    }
}
