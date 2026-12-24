package com.kvs.crm.channel.service;

import com.kvs.core.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Sends a WhatsApp message to a contact on the tenant's number. Used by the bot and by automatic replies, which run
 * without a signed-in rep, so there is no 24-hour check here: callers only use it right after a customer message.
 */
@Service
public class ContactMessenger {

    private final JdbcTemplate jdbc;
    private final WhatsAppClient whatsapp;
    private final SendingNumber sendingNumber;
    private final TemplateService templates;
    private final MediaUploads uploads;

    public ContactMessenger(JdbcTemplate jdbc, WhatsAppClient whatsapp, SendingNumber sendingNumber, TemplateService templates,
                            MediaUploads uploads) {
        this.uploads = uploads;
        this.jdbc = jdbc;
        this.whatsapp = whatsapp;
        this.sendingNumber = sendingNumber;
        this.templates = templates;
    }

    public String sendText(UUID contactId, String body) {
        Target target = target(contactId);
        return whatsapp.sendText(target.phoneNumberId(), target.to(), body);
    }

    /** A picture with an optional caption, from the number of the contact's conversation (uploaded to it once). Plan 24. */
    public String sendImage(UUID contactId, MediaUploads.Media media, String caption) {
        Target target = target(contactId);
        String mediaId = uploads.mediaId("flow_image", target.phoneNumberId(), media);
        return whatsapp.sendImage(target.phoneNumberId(), target.to(), mediaId, caption);
    }

    /** A flow's PDF (plan 24), uploaded to Meta once per number and reused, sent under its file name */
    public String sendDocument(UUID contactId, MediaUploads.Media media, String caption) {
        Target target = target(contactId);
        String mediaId = uploads.mediaId("flow_document", target.phoneNumberId(), media);
        return whatsapp.sendDocument(target.phoneNumberId(), target.to(), mediaId, media.fileName(), caption);
    }

    /** A link: a button that opens url, or (preview) the text with Meta's link preview. Plan 24. */
    public String sendLink(UUID contactId, String body, String label, String url, boolean preview) {
        Target target = target(contactId);
        return preview
                ? whatsapp.sendTextWithPreview(target.phoneNumberId(), target.to(), body)
                : whatsapp.sendLinkButton(target.phoneNumberId(), target.to(), body, label, url);
    }

    /** Asks the contact for permission to call them on WhatsApp, from the number of their conversation */
    public String sendCallPermissionRequest(UUID contactId, String body) {
        Target target = target(contactId);
        return whatsapp.sendCallPermissionRequest(target.phoneNumberId(), target.to(), body);
    }

    public String sendButtons(UUID contactId, String body, List<Map<String, String>> buttons) {
        return sendButtons(contactId, body, buttons, null);
    }

    /** Reply buttons, with a picture above the question when picture is set (plan 24) */
    public String sendButtons(UUID contactId, String body, List<Map<String, String>> buttons, MediaUploads.Media picture) {
        Target target = target(contactId);
        if (picture == null) {
            return whatsapp.sendButtons(target.phoneNumberId(), target.to(), body, buttons);
        }
        String header = uploads.mediaId("flow_image", target.phoneNumberId(), picture);
        return whatsapp.sendButtons(target.phoneNumberId(), target.to(), body, buttons, header);
    }

    public String sendList(UUID contactId, String body, String buttonLabel, List<Map<String, String>> rows) {
        Target target = target(contactId);
        return whatsapp.sendList(target.phoneNumberId(), target.to(), body, buttonLabel, rows);
    }

    /**
     * Stores a message the system sent (bot or automatic reply) in the conversation, as sender_type 'bot'.
     * It never counts as the rep's first response.
     */
    public void recordBotMessage(UUID conversationId, String contentType, String body, String metaMessageId, Instant now) {
        recordBotMessage(conversationId, contentType, body, metaMessageId, null, now);
    }

    /**
     * Stores a message the bot or a flow sent. templateName: the approved template it was, or null for a free-form message
     * (template sends are counted by name: the pop-up's most used, the daily call-permission limit).
     */
    public void recordBotMessage(UUID conversationId, String contentType, String body, String metaMessageId, String templateName, Instant now) {
        recordBotMessage(conversationId, contentType, body, metaMessageId, templateName, null, null, now);
    }

    /**
     * Stores a message the bot or a flow sent with its file (plan 24): mediaUrl is "flow-media:<id>" for a flow step's picture
     * or PDF (inbound files are "meta-media:<id>"), mediaType its content type. The conversation view shows the file.
     */
    public void recordBotMessage(UUID conversationId, String contentType, String body, String metaMessageId, String templateName,
                                 String mediaUrl, String mediaType, Instant now) {
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        Timestamp at = Timestamp.from(now);
        jdbc.update("INSERT INTO messages (tenant_id, conversation_id, sender_type, content_type, content_text, message_id, status, created_at, template_name, media_url, media_type) "
                + "VALUES (?, ?, 'bot', ?, ?, ?, 'sent', ?, ?, ?, ?)", tenant, conversationId, contentType, body, metaMessageId, at, templateName,
                mediaUrl, mediaType);
        jdbc.update("UPDATE conversations SET last_message_text = ?, last_message_at = ?, updated_at = ? WHERE id = ?",
                body, at, at, conversationId);
    }

    /** Stores a text the AI agent sent on its own (plan 21, phase 4): a bot message, marked, so the lead view can say who wrote it */
    public void recordAgentMessage(UUID conversationId, String body, String metaMessageId, Instant now) {
        recordBotMessage(conversationId, "text", body, metaMessageId, now);
        jdbc.update("UPDATE messages SET ai_generated = true WHERE message_id = ?", metaMessageId);
    }

    /** Shows the customer "typing…" and marks their message read. Meta hides it after 25 seconds, or when a message is sent. */
    public void showTyping(UUID conversationId, String customerMessageId) {
        whatsapp.showTyping(sendingNumber.forConversation(conversationId), customerMessageId);
    }

    /** Sends an approved template (for example a missed-call message) to the contact, in English */
    public String sendTemplate(UUID contactId, String name, List<String> params) {
        return sendTemplate(contactId, name, "en", params);
    }

    /** Sends an approved template in the given language code (en, hi) with values for its body variables */
    public String sendTemplate(UUID contactId, String name, String language, List<String> params) {
        Target target = target(contactId);
        return whatsapp.sendTemplate(target.phoneNumberId(), target.to(), name, language, params);
    }

    /** conversationId is null when the contact has no conversation yet, so there is no thread to store a message in */
    private record Target(String phoneNumberId, String to, UUID conversationId) {
    }

    /**
     * Sends free-form text and stores it in the contact's conversation, so it shows in the thread (a booking confirmation
     * inside the 24-hour window).
     */
    public String sendTextRecorded(UUID contactId, String body, Instant now) {
        Target target = target(contactId);
        String metaId = whatsapp.sendText(target.phoneNumberId(), target.to(), body);
        recordIfConversation(target, "text", body, metaId, null, now);
        return metaId;
    }

    /**
     * The approved template with this name, on the WABA of the number the contact's message goes from, or empty when
     * Meta has not approved it. Any enabled state counts: a system message such as a booking is not a rep's pop-up choice.
     */
    public Optional<TemplateService.Template> approvedTemplate(UUID contactId, String name) {
        Target target = target(contactId);
        String waba = templates.wabaOf(target.phoneNumberId());
        return waba == null ? Optional.empty() : templates.approvedNamed(waba, name, "en");
    }

    /** The WhatsApp Business Account of the number the contact's messages go from, or null when it has none saved */
    public String wabaOf(UUID contactId) {
        return templates.wabaOf(target(contactId).phoneNumberId());
    }

    /** Sends an approved template and stores its text in the contact's conversation. shownText is what the customer reads. */
    public String sendTemplateRecorded(UUID contactId, TemplateService.Template template, List<String> params, String shownText, Instant now) {
        Target target = target(contactId);
        String metaId = whatsapp.sendTemplate(target.phoneNumberId(), target.to(), template.name(), template.language(), params);
        recordIfConversation(target, "template", shownText, metaId, template.name(), now);
        return metaId;
    }

    /**
     * Sends a broadcast template from the chosen number (plan 17) to the phone frozen on the recipient row, and stores
     * what the customer reads in their most recent conversation, so a rep sees it in the thread. The conversation's last
     * message and its place in the Inbox are left as they are: a broadcast is not a conversation turn, and hundreds of
     * them must not jump to the top of the Inbox. Throws what WhatsAppClient throws; the caller sorts Meta's errors.
     */
    public String sendBroadcastTemplate(String phoneNumberId, String phoneE164, UUID contactId, String name, String language,
                                        List<String> params, String shownText, Instant now) {
        String to = phoneE164 == null ? "" : phoneE164.replaceAll("[^0-9]", "");
        if (to.isEmpty()) {
            throw new IllegalArgumentException("The recipient has no phone number");
        }
        String metaId = whatsapp.sendTemplate(phoneNumberId, to, name, language, params);
        List<UUID> conversations = jdbc.queryForList(
                "SELECT id FROM conversations WHERE contact_id = ? ORDER BY last_inbound_at DESC NULLS LAST, created_at DESC LIMIT 1",
                UUID.class, contactId);
        if (!conversations.isEmpty()) {
            String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
            jdbc.update("INSERT INTO messages (tenant_id, conversation_id, sender_type, content_type, content_text, template_name, "
                    + "message_id, status, created_at) VALUES (?, ?, 'bot', 'template', ?, ?, ?, 'sent', ?)",
                    tenant, conversations.get(0), shownText, name, metaId, Timestamp.from(now));
        }
        return metaId;
    }

    private void recordIfConversation(Target target, String contentType, String body, String metaId, String templateName, Instant now) {
        if (target.conversationId() != null) {
            recordBotMessage(target.conversationId(), contentType, body, metaId, templateName, now);
        }
    }

    /**
     * The contact's most recent conversation (a contact can have one per branch), and the number to send from. A contact
     * has no number of its own: the number follows the conversation, as SendingNumber says.
     */
    private Target target(UUID contactId) {
        String phone = jdbc.queryForObject("SELECT phone FROM contacts WHERE id = ?", String.class, contactId);
        String to = phone == null ? "" : phone.replaceAll("[^0-9]", "");
        if (to.isEmpty()) {
            throw new IllegalStateException("The contact has no phone number");
        }
        List<UUID> conversations = jdbc.queryForList(
                "SELECT id FROM conversations WHERE contact_id = ? ORDER BY last_inbound_at DESC NULLS LAST, created_at DESC LIMIT 1",
                UUID.class, contactId);
        if (conversations.isEmpty()) {
            // Nothing said yet: the tenant's default number
            return new Target(sendingNumber.forTenant(), to, null);
        }
        return new Target(sendingNumber.forConversation(conversations.get(0)), to, conversations.get(0));
    }
}
