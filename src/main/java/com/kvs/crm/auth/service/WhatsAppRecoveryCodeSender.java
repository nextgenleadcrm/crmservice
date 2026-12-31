package com.kvs.crm.auth.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.channel.service.SendingNumber;
import com.kvs.crm.channel.service.TemplateBindings;
import com.kvs.crm.channel.service.TemplateBindings.Purpose;
import com.kvs.crm.channel.service.WhatsAppClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Sends the forgot-password code as the approved authentication template (plan 12, Phase 3). The code goes straight to
 * WhatsApp: it is not stored in a conversation, so it never shows in the inbox. The template name is the tenant's own
 * (Settings -> Templates, else crm.password-recovery.template); the language and the copy-code button are settings, so
 * they can follow the template as it was approved in WhatsApp Manager.
 */
@Component
public class WhatsAppRecoveryCodeSender implements RecoveryCodeSender {

    private static final Logger log = LoggerFactory.getLogger(WhatsAppRecoveryCodeSender.class);

    private final WhatsAppClient client;
    private final SendingNumber sending;
    private final TemplateBindings bindings;
    private final String language;
    private final boolean copyCodeButton;

    public WhatsAppRecoveryCodeSender(WhatsAppClient client, SendingNumber sending, TemplateBindings bindings,
                                      @Value("${crm.password-recovery.language:en}") String language,
                                      @Value("${crm.password-recovery.copy-code-button:true}") boolean copyCodeButton) {
        this.client = client;
        this.sending = sending;
        this.bindings = bindings;
        this.language = language;
        this.copyCodeButton = copyCodeButton;
    }

    @Override
    public void send(String tenantId, String phoneDigits, String code) {
        // The tenant's number, its saved access token and its template name live in the tenant schema, so the send runs as that tenant
        TenantContext.runAs(tenantId, () -> {
            String from = sending.forTenant();
            String template = bindings.name(Purpose.PASSWORD_RECOVERY);
            String messageId = client.sendAuthenticationTemplate(from, phoneDigits, template, language, code, copyCodeButton);
            // Meta's message ID, so a send that never arrives can be looked up in WhatsApp Manager. No phone number or code is logged.
            log.info("Password recovery code accepted by WhatsApp: tenant {}, template {}, message {}", tenantId, template, messageId);
        });
    }
}
