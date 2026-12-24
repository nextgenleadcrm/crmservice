package com.kvs.crm.channel.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.campaign.service.BroadcastStatusListener;
import com.kvs.crm.contact.entity.Contact;
import com.kvs.crm.contact.service.ContactService;
import com.kvs.crm.contact.service.OptOutService;
import com.kvs.crm.inbox.entity.Conversation;
import com.kvs.crm.inbox.entity.Message;
import com.kvs.crm.inbox.repo.ConversationRepository;
import com.kvs.crm.inbox.repo.MessageRepository;
import com.kvs.crm.inbox.service.ConversationService;
import com.kvs.crm.automation.service.BotService;
import com.kvs.crm.automation.service.BotSettingsService;
import com.kvs.crm.automation.service.FlowEngine;
import com.kvs.crm.notification.service.LiveEvent;
import org.springframework.context.ApplicationEventPublisher;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.sales.service.LeadBranch;
import com.kvs.crm.sales.service.LeadService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Applies one inbound WhatsApp message or status update. Each call is one transaction on the current tenant's schema.
 * The sender's advisory lock comes first, so two messages from one customer are applied in order, and a duplicate
 * delivery (same Meta message ID) is a no-op that changes nothing.
 */
@Slf4j
@Service
public class WhatsAppInboundProcessor {

    private static final Map<String, Integer> RANK = Map.of("sending", 0, "sent", 1, "delivered", 2, "read", 3);

    /** The two buttons of the Hindi call-consent template (call_consent_hi), and the reply IDs a tap gets */
    static final String CONSENT_YES = "हाँ";
    static final String CONSENT_NO = "नहीं";
    static final String CONSENT_PREFIX = "call_consent:";

    private final JdbcTemplate jdbc;
    private final ContactService contacts;
    private final ConversationService conversations;
    private final ConversationRepository conversationRepository;
    private final MessageRepository messages;
    private final LeadService leads;
    private final RoutingEngine routing;
    private final Clock clock;
    private final BotService bot;
    private final BusinessHours hours;
    private final ContactMessenger messenger;
    private final ApplicationEventPublisher events;
    private final LeadBranch leadBranch;
    private final BotSettingsService settings;
    private final OptOutService optOut;
    /** Broadcast statuses and replies (plan 17); campaign tables are only touched through it */
    private final BroadcastStatusListener broadcasts;
    /** The customer's photos, voice notes, videos and documents (plan 31) */
    private final InboundMedia media;

    public WhatsAppInboundProcessor(LeadBranch leadBranch, JdbcTemplate jdbc, ContactService contacts, ConversationService conversations,
                                    ConversationRepository conversationRepository, MessageRepository messages, LeadService leads,
                                    RoutingEngine routing, Clock clock, BotService bot, BusinessHours hours,
                                    ContactMessenger messenger, ApplicationEventPublisher events, BotSettingsService settings,
                                    OptOutService optOut, BroadcastStatusListener broadcasts, InboundMedia media) {
        this.media = media;
        this.settings = settings;
        this.broadcasts = broadcasts;
        this.leadBranch = leadBranch;
        this.optOut = optOut;
        this.jdbc = jdbc;
        this.contacts = contacts;
        this.conversations = conversations;
        this.conversationRepository = conversationRepository;
        this.messages = messages;
        this.leads = leads;
        this.routing = routing;
        this.clock = clock;
        this.bot = bot;
        this.hours = hours;
        this.messenger = messenger;
        this.events = events;
    }

    @Transactional
    public void inbound(JsonNode message, String profileName, String phoneNumberId) {
        String messageId = field(message, "id");
        String from = field(message, "from");
        String fromUserId = field(message, "from_user_id");
        String senderKey = from != null ? from : fromUserId;
        if (messageId == null || senderKey == null) {
            log.warn("Skipping an inbound WhatsApp message without an id or a sender");
            return;
        }
        // Per tenant and sender. Advisory locks are database-wide, so the tenant is part of the key.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> null, TenantContext.current() + ":" + senderKey);

        if (messages.existsByMessageId(messageId)) {
            return; // duplicate delivery: nothing changes
        }

        Contact contact = contacts.findOrCreate(from, fromUserId, profileName);
        // The customer's first WhatsApp message is their consent to be contacted (contacts.consent_at)
        contacts.recordConsent(contact, clock.instant());
        // Numbers belong to the tenant, so the branch comes from the customer, not from the number they wrote to
        UUID branch = leadBranch.forContact(contact.getId());
        Conversation conversation = conversations.findOrCreate(contact.getId(), branch);

        Content content = Content.of(message);
        Message stored = new Message();
        stored.setConversationId(conversation.getId());
        stored.setPhoneNumberId(phoneNumberId);
        stored.setSenderType("customer");
        stored.setContentType(content.type());
        stored.setContentText(content.text());
        stored.setMediaUrl(content.mediaUrl());
        stored.setMediaType(content.mediaType());
        stored.setInteractiveReplyId(content.replyId());
        stored.setMessageId(messageId);
        stored.setStatus("delivered");
        messages.save(stored);
        if (content.mediaUrl() != null) {
            messages.flush(); // the file's row points at this message
            media.queue(stored.getId(), content.fileName());
        }
        // STOP / बंद leaves the customer out of later broadcasts; START brings them back (plan 17). The message still
        // reaches the rep as usual.
        OptOutService.Change optChange = optOut.onCustomerText(contact.getId(), content.text(), clock.instant());
        if (optChange != OptOutService.Change.NONE) {
            log.info("Contact {} {} broadcasts", contact.getId(), optChange == OptOutService.Change.OPTED_OUT ? "opted out of" : "opted back in to");
        }

        Instant now = Instant.now();
        conversation.setLastMessageText(content.summary());
        conversation.setLastMessageAt(now);
        conversation.setLastInboundAt(now);
        if (phoneNumberId != null) {
            conversation.setPhoneNumberId(phoneNumberId);
        }
        if (conversation.getFirstInboundAt() == null) {
            conversation.setFirstInboundAt(now);
        }
        conversation.setUnreadCount(conversation.getUnreadCount() + 1);
        conversation.setUpdatedAt(now);
        conversationRepository.save(conversation);

        Instant at = clock.instant();
        // A message within 7 days of a broadcast answers it: a lead it opens is credited to the broadcast (an ad click
        // keeps its own source), and the recipient row keeps the lead (plan 17, Phase 3)
        Optional<BroadcastStatusListener.Reply> broadcastReply = broadcasts.replyTo(contact.getId(), at);
        String source = referralSource(message);
        if (source == null && broadcastReply.isPresent()) {
            source = broadcastReply.get().source();
        }
        LeadService.Opened opened = leads.open(contact, conversation.getId(), branch, "WHATSAPP", phoneNumberId, source);
        broadcastReply.ifPresent(reply -> broadcasts.credit(reply, opened.deal().getId(), at));
        // Plan 29, §5: on a number that answers first on the phone app, Lead Desk makes and routes the lead but sends no bot or flow message
        boolean phoneFirst = phoneAnswersFirst(phoneNumberId);
        if (opened.created() && phoneFirst) {
            conversationRepository.flush();
            routing.route(opened.deal().getId(), Set.of(), "NEW", at);
        } else if (opened.created()) {
            // A new lead: the bot qualifies it first (it routes when the bot is done), or routes it now if the bot cannot start
            conversationRepository.flush(); // the bot and routing read and write these rows with plain SQL
            // Outside hours, the customer is told when the business opens: by the new-lead flow when it checks the hours
            // itself (its after_hours_text step), otherwise here
            if (!hours.isOpen(at) && !bot.flowHandlesAfterHours(opened.deal().getId())) {
                afterHoursReply(contact.getId(), conversation.getId(), at);
            }
            if (!bot.start(contact.getId(), opened.deal().getId(), conversation.getId(), at)) {
                routing.route(opened.deal().getId(), Set.of(), "NEW", at);
            }
        } else if (content.replyId() != null && content.replyId().startsWith(CONSENT_PREFIX)) {
            // The answer to the call-consent template: the bot is not involved. This message opened the 24-hour window,
            // so the rep can now ask WhatsApp's own call permission question.
            conversationRepository.flush();
        } else {
            // A lead that is already open: a reply during a bot session goes to the bot; otherwise nothing happens here.
            // The bot may move the conversation to another branch with plain SQL, so write the entity first.
            conversationRepository.flush();
            if (!phoneFirst) {
                bot.onCustomerReply(contact.getId(), content.replyId(), "text".equals(content.type()) ? content.text() : null, at);
            }
        }
        notifyOwner(contact.getId(), conversation.getId());
        // The AI agent may answer a text (plan 21, phase 4). STOP and START are not questions.
        if ("text".equals(field(message, "type")) && content.text() != null && optChange == OptOutService.Change.NONE) {
            events.publishEvent(new CustomerWrote(stored.getId(), messageId));
        }
    }

    /** True when this coexistence number answers first on the phone app (whatsapp_config.answers_first, plan 29, §5) */
    private boolean phoneAnswersFirst(String phoneNumberId) {
        if (phoneNumberId == null) {
            return false;
        }
        Boolean on = jdbc.queryForObject("SELECT coalesce(bool_or(coexistence AND answers_first = 'PHONE_APP'), false) "
                + "FROM whatsapp_config WHERE phone_number_id = ?", Boolean.class, phoneNumberId);
        return Boolean.TRUE.equals(on);
    }

    /** Tells the lead's owner, and the managers, that the customer wrote. The conversation id is read from the lead, because the bot
     * may have moved the lead to another branch's conversation. Sent after the commit, so nothing is sent for a rolled-back message. */
    private void notifyOwner(UUID contactId, UUID conversationId) {
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        jdbc.query("SELECT id, assigned_to, conversation_id FROM deals WHERE contact_id = ? AND status = 'open'", rs -> {
            UUID dealId = rs.getObject("id", UUID.class);
            UUID owner = rs.getObject("assigned_to", UUID.class);
            events.publishEvent(LiveEvent.toOwnerAndManagers(tenant, owner, "lead.message",
                    Map.of("dealId", dealId, "conversationId", rs.getObject("conversation_id") == null ? conversationId : rs.getObject("conversation_id", UUID.class))));
        }, contactId);
    }

    /**
     * Tells the customer when the business next opens, in the tenant's own hours (business_hours). A failed send is logged and
     * never fails the inbound message.
     */
    private void afterHoursReply(UUID contactId, UUID conversationId, Instant now) {
        try {
            String body = afterHoursText(settings.current().afterHoursText(), hours.week(), now);
            String metaId = messenger.sendText(contactId, body);
            messenger.recordBotMessage(conversationId, "text", body, metaId, now);
        } catch (RuntimeException e) {
            log.warn("After-hours reply not sent: {}", e.getMessage());
        }
    }

    /** The after-hours reply with the built-in text: the tenant's hours in words, and the next opening after now. */
    static String afterHoursText(BusinessHours.Week week, Instant now) {
        return afterHoursText(BotSettingsService.Texts.DEFAULT_AFTER_HOURS, week, now);
    }

    /**
     * The after-hours reply from the admin's text: {hours} becomes the tenant's hours in words and {opening} the next opening
     * after now. Any other text is sent as it is.
     */
    static String afterHoursText(String template, BusinessHours.Week week, Instant now) {
        return template.replace("{hours}", week.describe()).replace("{opening}", week.describeOpening(now));
    }

    /** Moves a message status forward only, because Meta can deliver status updates out of order. */
    @Transactional
    public void status(JsonNode status) {
        String messageId = field(status, "id");
        String next = field(status, "status");
        if (messageId == null || next == null) {
            return;
        }
        // A broadcast message's row moves too, whether or not the customer has a thread to store it in
        JsonNode firstError = status.path("errors").path(0);
        broadcasts.onStatus(messageId, next, statusTime(status), firstError.path("code").isInt() ? firstError.path("code").asInt() : null,
                field(firstError, "title"));
        messages.findByMessageId(messageId).ifPresent(m -> {
            if ("failed".equals(next)) {
                if (!"read".equals(m.getStatus())) {
                    JsonNode error = status.path("errors").path(0);
                    m.setStatus("failed");
                    m.setErrorCode(error.path("code").isInt() ? error.path("code").asInt() : null);
                    m.setErrorTitle(field(error, "title"));
                    m.setErrorDetails(field(error, "details"));
                    messages.save(m);
                }
                return;
            }
            Integer current = RANK.get(m.getStatus());
            Integer incoming = RANK.get(next);
            if (incoming != null && current != null && incoming > current) {
                m.setStatus(next);
                messages.save(m);
            }
        });
    }

    /** When Meta says the status happened (its timestamp, in epoch seconds), or now when it gives none */
    private Instant statusTime(JsonNode status) {
        String ts = field(status, "timestamp");
        try {
            return ts == null ? clock.instant() : Instant.ofEpochSecond(Long.parseLong(ts));
        } catch (NumberFormatException e) {
            return clock.instant();
        }
    }

    private static String referralSource(JsonNode message) {
        String adId = field(message.path("referral"), "source_id");
        return adId == null ? null : "ctwa_ad:" + adId;
    }

    static String field(JsonNode node, String name) {
        JsonNode value = node.path(name);
        return value.isMissingNode() || value.isNull() || value.asText().isBlank() ? null : value.asText();
    }

    /** What a message holds, mapped onto the messages table content types. */
    record Content(String type, String text, String mediaUrl, String mediaType, String replyId, String fileName) {

        Content(String type, String text, String mediaUrl, String mediaType, String replyId) {
            this(type, text, mediaUrl, mediaType, replyId, null);
        }

        static Content of(JsonNode message) {
            String kind = field(message, "type");
            if (kind == null) {
                kind = "unknown";
            }
            switch (kind) {
                case "text":
                    return new Content("text", message.path("text").path("body").asText(null), null, null, null);
                case "interactive": {
                    JsonNode interactive = message.path("interactive");
                    if ("call_permission_reply".equals(field(interactive, "type"))) {
                        // The customer's answer to "may we call you?" (plan 11, Phase 2)
                        JsonNode r = interactive.path("call_permission_reply");
                        boolean yes = "accept".equals(field(r, "response"));
                        String text = !yes ? "Declined calls from the business"
                                : r.path("is_permanent").asBoolean(false) ? "Allowed calls from the business" : "Allowed calls from the business for 7 days";
                        return new Content("interactive", text, null, null, "call_permission:" + (yes ? "accept" : "reject"));
                    }
                    JsonNode reply = interactive.has("button_reply") ? interactive.path("button_reply") : interactive.path("list_reply");
                    return new Content("interactive", field(reply, "title"), null, null, field(reply, "id"));
                }
                case "button": {
                    // A tap on a quick-reply button of a template: the call-consent answer (plan 14), or any other template button
                    String text = field(message.path("button"), "text");
                    // NFC, so a Devanagari label compares equal whatever codepoints Meta's copy uses
                    String answer = text == null ? null : java.text.Normalizer.normalize(text.trim(), java.text.Normalizer.Form.NFC);
                    // Any other button: its text, so a template-reply flow can start on it (FlowEngine.startFromTemplateTap)
                    String replyId = CONSENT_YES.equals(answer) ? CONSENT_PREFIX + "yes"
                            : CONSENT_NO.equals(answer) ? CONSENT_PREFIX + "no"
                            : answer == null || answer.isEmpty() ? null : FlowEngine.TEMPLATE_BUTTON + answer;
                    return new Content("interactive", text, null, null, replyId);
                }
                case "image":
                case "sticker":
                case "document":
                case "audio":
                case "video": {
                    JsonNode media = message.path(kind);
                    String id = field(media, "id");
                    // The row keeps Meta's media id; InboundMedia fetches the file. A sticker is a small picture (WebP).
                    return new Content("sticker".equals(kind) ? "image" : kind, field(media, "caption"),
                            id == null ? null : InboundMedia.URL_PREFIX + id, field(media, "mime_type"), null, field(media, "filename"));
                }
                default:
                    // Not supported yet: keep the row so the conversation shows that something arrived
                    return new Content("text", "[" + kind + " message]", null, null, null);
            }
        }

        String summary() {
            return text != null ? text : "[" + type + "]";
        }
    }
}
