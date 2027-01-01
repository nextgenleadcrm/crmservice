package com.kvs.crm.channel.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.crm.channel.service.TemplateService.AuthOptions;
import com.kvs.crm.channel.service.TemplateService.TemplateRequest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * The password-recovery code template (verify_password_recovery, Authentication, English) as a DRAFT in a WhatsApp account,
 * made when the account is first connected, so a new tenant only has to submit it to Meta. A draft is not sent to Meta;
 * an admin submits it in Templates. A row that already exists (same account, name and language) is never changed.
 */
public final class PasswordRecoveryTemplate {

    /** The default name the recovery sender uses when the tenant has no binding (TemplateBindings, crm.password-recovery.template) */
    public static final String NAME = "verify_password_recovery";
    /** The language the recovery sender uses (crm.password-recovery.language) */
    public static final String LANGUAGE = "en";
    /** The extras the editor shows by default for a code: security note, a 10-minute expiry, Copy code */
    static final AuthOptions DEFAULT_AUTH = new AuthOptions(true, 10, "COPY_CODE", null, null, null);

    private PasswordRecoveryTemplate() {
    }

    /**
     * Inserts the draft into the tenant schema for this WABA, in the caller's transaction. Does nothing when the account
     * already has a template with that name and language.
     */
    public static void seedDraft(JdbcTemplate jdbc, ObjectMapper json, String tenantId, String wabaId, UUID createdBy, Instant now) {
        TemplateRequest r = TemplateService.authRequest(new TemplateRequest(NAME, LANGUAGE, null, null, null, null,
                TemplateService.AUTHENTICATION, null, false, TemplateService.TEXT, DEFAULT_AUTH));
        String authJson;
        try {
            authJson = json.writeValueAsString(r.auth());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("The authentication options could not be written", e);
        }
        Timestamp ts = Timestamp.from(now);
        jdbc.update("INSERT INTO whatsapp_template (tenant_id, waba_id, name, language, category, header_text, body, footer_text, "
                        + "variables, buttons, call_permission, header_format, auth_options, status, enabled, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, NULL, ?, ?, CAST('[]' AS jsonb), CAST('[]' AS jsonb), false, ?, CAST(? AS jsonb), "
                        + "'DRAFT', true, ?, ?, ?) "
                        + "ON CONFLICT (waba_id, name, language) DO NOTHING",
                tenantId, wabaId, NAME, LANGUAGE, TemplateService.AUTHENTICATION, r.body(), r.footerText(),
                TemplateService.TEXT, authJson, createdBy, ts, ts);
    }
}
