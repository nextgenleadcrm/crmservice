package com.kvs.crm.inbox.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.MetaCallException;
import com.kvs.crm.channel.service.MetaGraph;
import com.kvs.crm.channel.service.SenderLock;
import com.kvs.crm.channel.service.TemplateBindings;
import com.kvs.crm.channel.service.TemplateBindings.Purpose;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.contact.entity.Contact;
import com.kvs.crm.contact.service.ContactService;
import com.kvs.crm.inbox.entity.Conversation;
import com.kvs.crm.auth.mobile.MobileSessions;
import com.kvs.crm.notification.service.LiveEvent;
import com.kvs.crm.notification.service.LiveHub;
import com.kvs.crm.routing.service.NumberTeam;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.routing.service.RoutingTick;
import com.kvs.crm.sales.service.CallbackTasks;
import com.kvs.crm.sales.service.LeadBranch;
import com.kvs.crm.sales.service.LeadService;
import com.kvs.crm.web.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * WhatsApp voice calls (docs/plans/11-whatsapp-calling.md, Phase 1: the customer calls in).
 * The browser carries the audio straight to Meta over WebRTC; this service passes the SDP offer and answer between Meta's
 * "calls" webhook and the browser, decides who rings, lets exactly one person answer, and records the call.
 */
@Slf4j
@Service
public class WhatsAppCallService {

    /** A missed call asks for a callback within this time, as an Exotel missed call does */
    static final Duration CALLBACK_WITHIN = Duration.ofMinutes(15);

    private final JdbcTemplate jdbc;
    private final ContactService contacts;
    private final ConversationService conversations;
    private final LeadService leads;
    private final LeadBranch leadBranch;
    private final RoutingEngine routing;
    private final NumberTeam numbers;
    private final MetaGraph meta;
    private final ChannelSettings settings;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final com.kvs.crm.channel.service.ContactMessenger messenger;
    private final com.kvs.crm.channel.service.SendingNumber sendingNumber;
    private final com.kvs.crm.channel.service.TemplateService templates;
    private final TemplateBindings bindings;
    private final LiveHub hub;
    private final MobileSessions mobileSessions;
    private final CallbackTasks callbacks;

    public WhatsAppCallService(JdbcTemplate jdbc, ContactService contacts, ConversationService conversations, LeadService leads,
                               LeadBranch leadBranch, RoutingEngine routing, NumberTeam numbers, MetaGraph meta, ChannelSettings settings,
                               ApplicationEventPublisher events, Clock clock,
                               com.kvs.crm.channel.service.ContactMessenger messenger, com.kvs.crm.channel.service.SendingNumber sendingNumber,
                               com.kvs.crm.channel.service.TemplateService templates, TemplateBindings bindings,
                               LiveHub hub, MobileSessions mobileSessions, CallbackTasks callbacks) {
        this.callbacks = callbacks;
        this.hub = hub;
        this.mobileSessions = mobileSessions;
        this.messenger = messenger;
        this.sendingNumber = sendingNumber;
        this.templates = templates;
        this.bindings = bindings;
        this.jdbc = jdbc;
        this.contacts = contacts;
        this.conversations = conversations;
        this.leads = leads;
        this.leadBranch = leadBranch;
        this.routing = routing;
        this.numbers = numbers;
        this.meta = meta;
        this.settings = settings;
        this.events = events;
        this.clock = clock;
    }

    /** answeredBy is the person on our side: who answered a call in, or who placed a call out */
    private record Call(String id, UUID dealId, UUID conversationId, UUID contactId, String phoneNumberId, String direction,
                        String status, UUID answeredBy, Instant answeredAt) {
        boolean outgoing() {
            return "BUSINESS_INITIATED".equals(direction);
        }
    }

    /** What the customer sees when asked for permission to call (plan 11, Phase 2) */
    static final String PERMISSION_TEXT = "May we call you on WhatsApp about your enquiry?";
    /** The same question in Hindi, for a contact whose language the bot set to hi. WhatsApp's own buttons stay as Meta sets them. */
    static final String PERMISSION_TEXT_HI = "क्या हम आपकी पूछताछ के बारे में WhatsApp पर आपको कॉल कर सकते हैं?";
    /** How long the connect webhook of a call out waits for the call's row (Meta can answer before our insert commits) */
    private static final int ROW_WAIT_TRIES = 15;

    // ===== Meta's webhook =====

    /**
     * One entry of value.calls[]. Safe to apply twice: the webhook controller applies a "connect" at once (the customer
     * hangs up after about a minute) and the inbound job applies the stored event again later.
     */
    @Transactional
    public void onWebhook(JsonNode call, JsonNode value, String phoneNumberId) {
        String id = text(call, "id");
        String event = text(call, "event");
        if (id == null || event == null) {
            return;
        }
        if ("BUSINESS_INITIATED".equals(text(call, "direction"))) {
            if ("connect".equals(event)) {
                outgoingAnswer(id, call);
            } else if ("terminate".equals(event)) {
                terminate(id, call);
            }
            return;
        }
        if ("connect".equals(event)) {
            connect(id, call, value, phoneNumberId);
        } else if ("terminate".equals(event)) {
            terminate(id, call);
        }
    }

    private void connect(String id, JsonNode call, JsonNode value, String phoneNumberId) {
        String from = text(call, "from");
        String fromUserId = text(call, "from_user_id");
        String sdp = call.path("session").path("sdp").asText(null);
        if ((from == null && fromUserId == null) || sdp == null || phoneNumberId == null) {
            log.warn("Skipping a WhatsApp call connect without a caller, an SDP offer or a number");
            return;
        }
        // The same lock as an inbound message from this customer, so a call and a message don't open two leads
        SenderLock.take(jdbc, from != null ? from : fromUserId);
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM whatsapp_call WHERE id = ?)", Boolean.class, id))) {
            return; // already applied
        }
        Contact contact = contacts.findOrCreate(from, fromUserId, profileName(value, from));
        UUID branch = leadBranch.forContact(contact.getId());
        Conversation conversation = conversations.findOrCreate(contact.getId(), branch);
        Instant now = clock.instant();
        jdbc.update("UPDATE conversations SET phone_number_id = ?, updated_at = ? WHERE id = ?",
                phoneNumberId, Timestamp.from(now), conversation.getId());
        // A new lead is not routed yet: whoever answers takes it, and an unanswered call routes it (see missed)
        UUID dealId = leads.open(contact, conversation.getId(), branch, "WHATSAPP", phoneNumberId, null).deal().getId();
        jdbc.update("INSERT INTO whatsapp_call (id, tenant_id, deal_id, conversation_id, contact_id, phone_number_id, direction, status, offer_sdp, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 'USER_INITIATED', 'RINGING', ?, ?)",
                id, tenant(), dealId, conversation.getId(), contact.getId(), phoneNumberId, sdp, Timestamp.from(now));

        Map<String, Object> data = new HashMap<>();
        data.put("callId", id);
        data.put("dealId", dealId);
        data.put("conversationId", conversation.getId());
        data.put("name", contact.getName());
        data.put("phone", contact.getPhone());
        data.put("sdp", sdp);
        ring(dealId, "call.incoming", data);
    }

    private void terminate(String id, JsonNode call) {
        Call c = find(id, false);
        if (c == null || "ENDED".equals(c.status()) || "MISSED".equals(c.status()) || "FAILED".equals(c.status())) {
            return; // unknown or already final
        }
        Instant now = clock.instant();
        Integer duration = call.path("duration").isNumber() ? call.path("duration").asInt() : null;
        String error = call.path("errors").path(0).path("message").asText(null);
        if ("ANSWERED".equals(c.status())) {
            int secs = duration != null ? duration : (int) Duration.between(c.answeredAt(), now).toSeconds();
            jdbc.update("UPDATE whatsapp_call SET status = 'ENDED', ended_at = ?, duration_sec = ?, error = ? WHERE id = ?",
                    Timestamp.from(now), secs, error, id);
        } else if ("DECLINED".equals(c.status())) {
            jdbc.update("UPDATE whatsapp_call SET ended_at = ? WHERE id = ?", Timestamp.from(now), id);
        } else {
            jdbc.update("UPDATE whatsapp_call SET status = 'MISSED', offer_sdp = NULL, ended_at = ?, error = ? WHERE id = ?",
                    Timestamp.from(now), error, id);
            if (!c.outgoing()) {
                missed(c, now);
            }
        }
        tell(c, "call.ended", Map.of("callId", id, "dealId", c.dealId()));
    }

    /** Nobody answered: route the lead if it has no owner, and give the owner a callback task, as for an Exotel missed call */
    private void missed(Call c, Instant now) {
        UUID owner = owner(c.dealId());
        if (owner == null && "open".equals(jdbc.queryForObject("SELECT status FROM deals WHERE id = ?", String.class, c.dealId()))) {
            routing.route(c.dealId(), Set.of(), "NEW", now);
            owner = owner(c.dealId());
        }
        jdbc.update("INSERT INTO task (tenant_id, deal_id, owner_id, type, due_at, created_at) VALUES (?, ?, ?, 'CALLBACK', ?, ?)",
                tenant(), c.dealId(), owner, Timestamp.from(now.plus(CALLBACK_WITHIN)), Timestamp.from(now));
        events.publishEvent(LiveEvent.toOwnerAndManagers(tenant(), owner, "call.missed", Map.of("dealId", c.dealId())));
    }

    // ===== The rep's browser =====

    /**
     * Answers a ringing call with the browser's SDP answer. The row lock makes the first person to answer the only one;
     * Meta is told while the lock is held, so a failed answer leaves the call ringing for the others.
     */
    @Transactional
    public Map<String, Object> answer(UserRef caller, String callId, String sdpAnswer) {
        if (sdpAnswer == null || sdpAnswer.isBlank()) {
            throw ApiException.badRequest("sdp_required", "The browser's call answer is missing");
        }
        Call c = find(callId, true);
        if (c == null) {
            throw ApiException.notFound();
        }
        if (!"RINGING".equals(c.status())) {
            throw ApiException.conflict("call_not_ringing", "ANSWERED".equals(c.status())
                    ? "Someone else answered this call." : "This call has ended.");
        }
        if (!mayAnswer(caller, c.dealId())) {
            throw ApiException.forbidden("not_your_call", "This call is on a number you don't answer.");
        }
        String token = token(c.phoneNumberId());
        try {
            meta.answerCall("pre_accept", token, c.phoneNumberId(), callId, "pre_accept", sdpAnswer);
            meta.answerCall("accept", token, c.phoneNumberId(), callId, "accept", sdpAnswer);
        } catch (MetaCallException e) {
            throw ApiException.badRequest("call_failed", "WhatsApp did not take the call: " + e.error().message());
        }
        Instant now = clock.instant();
        jdbc.update("UPDATE whatsapp_call SET status = 'ANSWERED', answered_by = ?, answered_at = ?, offer_sdp = NULL WHERE id = ?",
                caller.id(), Timestamp.from(now), callId);
        UUID owner = owner(c.dealId());
        if (owner == null) {
            takeLead(c.dealId(), caller.id(), now);
        }
        replied(c, now);
        ring(c.dealId(), "call.taken", Map.of("callId", callId, "dealId", c.dealId(), "answeredBy", caller.id()));
        return Map.of("callId", callId, "dealId", c.dealId(), "conversationId", c.conversationId());
    }

    /** Hangs up a call this person answered. Meta is always told, even when the audio has already stopped. */
    @Transactional
    public void hangup(UserRef caller, String callId) {
        Call c = find(callId, true);
        if (c == null) {
            throw ApiException.notFound();
        }
        boolean calling = c.outgoing() && "RINGING".equals(c.status());
        if (!"ANSWERED".equals(c.status()) && !calling) {
            return; // already ended: nothing to do
        }
        if (!caller.id().equals(c.answeredBy()) && !caller.isManager()) {
            throw ApiException.forbidden("not_your_call", "Only the person on the call can hang it up.");
        }
        try {
            meta.endCall("terminate", token(c.phoneNumberId()), c.phoneNumberId(), callId, "terminate");
        } catch (MetaCallException e) {
            // The call is over for us either way; Meta's own terminate webhook ends it on its side
            log.warn("WhatsApp terminate failed for a call: {}", e.error().message());
        }
        Instant now = clock.instant();
        if (calling) {
            jdbc.update("UPDATE whatsapp_call SET status = 'MISSED', ended_at = ? WHERE id = ?", Timestamp.from(now), callId);
        } else {
            jdbc.update("UPDATE whatsapp_call SET status = 'ENDED', ended_at = ?, duration_sec = ? WHERE id = ?",
                    Timestamp.from(now), (int) Duration.between(c.answeredAt(), now).toSeconds(), callId);
        }
        tell(c, "call.ended", Map.of("callId", callId, "dealId", c.dealId()));
    }

    /** The calls still ringing that this person may answer, for a browser that opens after the ring started */
    public List<Map<String, Object>> ringing(UserRef caller) {
        return jdbc.query("SELECT w.id, w.deal_id, w.conversation_id, w.offer_sdp, c.name, c.phone FROM whatsapp_call w "
                        + "JOIN contacts c ON c.id = w.contact_id WHERE w.status = 'RINGING' AND w.direction = 'USER_INITIATED' AND w.created_at > ? ORDER BY w.created_at",
                (rs, i) -> {
                    Map<String, Object> m = new HashMap<>();
                    m.put("callId", rs.getString("id"));
                    m.put("dealId", rs.getObject("deal_id", UUID.class));
                    m.put("conversationId", rs.getObject("conversation_id", UUID.class));
                    m.put("sdp", rs.getString("offer_sdp"));
                    m.put("name", rs.getString("name"));
                    m.put("phone", rs.getString("phone"));
                    return m;
                }, Timestamp.from(clock.instant().minus(Duration.ofMinutes(2))))
                .stream().filter(m -> mayAnswer(caller, (UUID) m.get("dealId"))).toList();
    }

    // ===== Calling the customer (Phase 2) =====

    /**
     * Whether this person may call the lead's customer now, or ask them for permission first. Meta decides: a customer
     * who called us in the last 7 days, or who allowed calls, may be called; anyone else must be asked, at most once a day
     * and twice a week. Inside the 24-hour window the ask is free-form; outside it, the approved call-consent template is sent
     * (consentReady says whether that is possible for this customer).
     */
    public Map<String, Object> permission(UserRef caller, UUID dealId) {
        Target t = target(caller, dealId);
        JsonNode body;
        try {
            body = meta.callPermission("call_permissions", token(t.phoneNumberId()), t.phoneNumberId(), t.to());
        } catch (MetaCallException e) {
            throw ApiException.badRequest("call_failed", "WhatsApp did not say whether this customer can be called: " + e.error().message());
        }
        boolean canCall = false;
        boolean canAsk = false;
        for (JsonNode a : body.path("actions")) {
            String name = a.path("action_name").asText("");
            boolean ok = a.path("can_perform_action").asBoolean(false);
            if ("start_call".equals(name)) {
                canCall = ok;
            } else if ("send_call_permission_request".equals(name)) {
                canAsk = ok;
            }
        }
        Map<String, Object> m = new HashMap<>();
        m.put("permission", body.path("permission").path("status").asText("no_permission"));
        m.put("canCall", canCall);
        m.put("canAsk", canAsk);
        m.put("windowOpen", t.windowOpen());
        // Outside the window, the ask goes out as the approved call-consent template (see askPermission)
        Optional<TemplateService.Template> consent = t.windowOpen() ? Optional.empty() : consentTemplate(t, contactLanguage(t.contactId()));
        m.put("consentReady", t.windowOpen() || consent.isPresent());
        // "permission": one-tap Allow calls template; "consent": the older हाँ / नहीं template; null inside the window
        m.put("consentKind", consent.map(c -> c.callPermission() ? "permission" : "consent").orElse(null));
        m.put("consentSent", !t.windowOpen() && consentSentWithin24h(t));
        return m;
    }

    /**
     * Whether a call-permission or call-consent template already went to this conversation in the last 24 hours: one
     * ask a day, not a loop (Meta also allows one call-permission request a day)
     */
    private boolean consentSentWithin24h(Target t) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM messages WHERE conversation_id = ? AND created_at > ? AND template_name IS NOT NULL "
                        + "AND (template_name = ? OR template_name IN (SELECT name FROM whatsapp_template WHERE call_permission))",
                Integer.class, t.conversationId(), Timestamp.from(clock.instant().minus(Duration.ofHours(24))), consentTemplateName());
        return count != null && count > 0;
    }

    /**
     * Asks the customer whether we may call them. Inside the 24-hour window this is WhatsApp's own "may we call you?"
     * message. Outside it, an approved call-permission template goes out: the same "Allow calls" request with our text,
     * so the customer taps once. Until one is approved, a Hindi customer gets the older call_consent_hi (हाँ / नहीं),
     * whose yes only opens the window, so the rep must ask again.
     */
    @Transactional
    public void askPermission(UserRef caller, UUID dealId) {
        Target t = target(caller, dealId);
        refuseOnCoexistence(t.phoneNumberId());
        // The question follows the contact's language, as the bot recorded it (contacts.language: hi, en or null)
        String language = contactLanguage(t.contactId());
        if (!t.windowOpen()) {
            askWithConsentTemplate(caller, t, language);
            return;
        }
        String text = "hi".equals(language) ? PERMISSION_TEXT_HI : PERMISSION_TEXT;
        String metaId;
        try {
            metaId = messenger.sendCallPermissionRequest(t.contactId(), text);
        } catch (RuntimeException e) {
            throw ApiException.badRequest("call_failed", "WhatsApp did not send the request: " + e.getMessage());
        }
        Timestamp at = Timestamp.from(clock.instant());
        jdbc.update("INSERT INTO messages (tenant_id, conversation_id, phone_number_id, sender_type, sender_id, content_type, content_text, message_id, status, created_at) "
                + "VALUES (?, ?, ?, 'agent', ?, 'interactive', ?, ?, 'sent', ?)", tenant(), t.conversationId(), t.phoneNumberId(), caller.id(),
                "Asked to call: " + text, metaId, at);
        jdbc.update("UPDATE conversations SET last_message_text = ?, last_message_at = ?, updated_at = ? WHERE id = ?",
                "Asked to call on WhatsApp", at, at, t.conversationId());
    }

    /** The contact's language as the bot recorded it: hi, en or null */
    private String contactLanguage(UUID contactId) {
        return jdbc.queryForObject("SELECT language FROM contacts WHERE id = ?", String.class, contactId);
    }

    /**
     * The template to ask with outside the window, for this customer's language: an approved call-permission template
     * (one tap), else for Hindi the older call_consent_hi (plan 14). A contact without a language counts as English.
     */
    private Optional<TemplateService.Template> consentTemplate(Target t, String language) {
        String waba = templates.wabaOf(t.phoneNumberId());
        if (waba == null) {
            return Optional.empty();
        }
        String lang = "hi".equals(language) ? "hi" : "en";
        Optional<TemplateService.Template> permission = templates.approvedCallPermission(waba, lang);
        if (permission.isPresent() || !"hi".equals(lang)) {
            return permission;
        }
        return templates.approvedNamed(waba, consentTemplateName(), "hi");
    }

    /**
     * The Hindi call-consent template (plan 14), sent outside the 24-hour window. Its buttons are the answers. The name is the
     * tenant's own binding (Settings -> Templates), else call_consent_hi.
     */
    private String consentTemplateName() {
        return bindings.name(Purpose.CALL_CONSENT_HI);
    }

    /** Outside the 24-hour window: the approved call-consent template, recorded in the conversation as sent by this rep */
    private void askWithConsentTemplate(UserRef caller, Target t, String language) {
        TemplateService.Template consent = consentTemplate(t, language).orElseThrow(() -> ApiException.conflict("consent_template_missing",
                "The customer last wrote over 24 hours ago. Asking now sends the call-consent template, which is not approved for this customer yet."));
        if (consentSentWithin24h(t)) {
            throw ApiException.conflict("consent_already_sent", "The call-consent message was already sent to this customer in the last 24 hours. Ask again tomorrow.");
        }
        String metaId;
        try {
            metaId = messenger.sendTemplate(t.contactId(), consent.name(), consent.language(), List.of());
        } catch (RuntimeException e) {
            throw ApiException.badRequest("call_failed", "WhatsApp did not send the request: " + e.getMessage());
        }
        Timestamp at = Timestamp.from(clock.instant());
        jdbc.update("INSERT INTO messages (tenant_id, conversation_id, phone_number_id, sender_type, sender_id, content_type, content_text, message_id, status, created_at, template_name) "
                + "VALUES (?, ?, ?, 'agent', ?, 'template', ?, ?, 'sent', ?, ?)", tenant(), t.conversationId(), t.phoneNumberId(), caller.id(),
                "Asked to call: " + consent.body(), metaId, at, consent.name());
        jdbc.update("UPDATE conversations SET last_message_text = ?, last_message_at = ?, updated_at = ? WHERE id = ?",
                "Asked to call on WhatsApp", at, at, t.conversationId());
    }

    /** Calls the customer with this browser's SDP offer. Meta's connect webhook brings the answer to this person's browser. */
    @Transactional
    public Map<String, Object> start(UserRef caller, UUID dealId, String sdpOffer) {
        if (sdpOffer == null || sdpOffer.isBlank()) {
            throw ApiException.badRequest("sdp_required", "The browser's call offer is missing");
        }
        Target t = target(caller, dealId);
        refuseOnCoexistence(t.phoneNumberId());
        String id;
        try {
            id = meta.startCall("connect", token(t.phoneNumberId()), t.phoneNumberId(), t.to(), sdpOffer);
        } catch (MetaCallException e) {
            Integer code = e.error().code();
            String why = code != null && code == 138006 ? "The customer has not allowed calls. Ask for permission first."
                    : code != null && code == 138037 ? "The number has reached WhatsApp's calling limit for now."
                    : "WhatsApp did not place the call: " + e.error().message();
            throw ApiException.badRequest("call_failed", why);
        }
        jdbc.update("INSERT INTO whatsapp_call (id, tenant_id, deal_id, conversation_id, contact_id, phone_number_id, direction, status, answered_by, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 'BUSINESS_INITIATED', 'RINGING', ?, ?)",
                id, tenant(), dealId, t.conversationId(), t.contactId(), t.phoneNumberId(), caller.id(), Timestamp.from(clock.instant()));
        return Map.of("callId", id, "dealId", dealId);
    }

    /** Meta's answer to our offer, for the browser that placed the call. It can arrive before start() has committed the row. */
    private void outgoingAnswer(String id, JsonNode call) {
        String sdp = call.path("session").path("sdp").asText(null);
        if (sdp == null) {
            return;
        }
        Call c = find(id, false);
        for (int i = 0; c == null && i < ROW_WAIT_TRIES; i++) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            c = find(id, false);
        }
        if (c == null || c.answeredBy() == null) {
            log.warn("WhatsApp connect for a call out this service did not place");
            return;
        }
        events.publishEvent(LiveEvent.toRep(tenant(), c.answeredBy(), "call.answer", Map.of("callId", id, "dealId", c.dealId(), "sdp", sdp)));
    }

    /** A call status (value.statuses[] with type "call") for a call out: RINGING, ACCEPTED or REJECTED */
    @Transactional
    public void onStatus(JsonNode status) {
        if (!"call".equals(text(status, "type"))) {
            return;
        }
        String id = text(status, "id");
        String state = text(status, "status");
        Call c = id == null ? null : find(id, true);
        if (c == null || !c.outgoing() || state == null) {
            return;
        }
        Instant now = clock.instant();
        if ("ACCEPTED".equals(state) && "RINGING".equals(c.status())) {
            jdbc.update("UPDATE whatsapp_call SET status = 'ANSWERED', answered_at = ? WHERE id = ?", Timestamp.from(now), id);
            replied(c, now);
        } else if ("REJECTED".equals(state) && "RINGING".equals(c.status())) {
            jdbc.update("UPDATE whatsapp_call SET status = 'DECLINED', ended_at = ? WHERE id = ?", Timestamp.from(now), id);
            tell(c, "call.ended", Map.of("callId", id, "dealId", c.dealId(), "reason", "declined"));
            return;
        }
        tell(c, "call.status", Map.of("callId", id, "dealId", c.dealId(), "status", state));
    }

    private record Target(UUID contactId, UUID conversationId, String phoneNumberId, String to, boolean windowOpen) {
    }

    /** The customer and number a call out goes to: the lead's WhatsApp conversation and the number it uses */
    private Target target(UserRef caller, UUID dealId) {
        if (!mayAnswer(caller, dealId)) {
            throw ApiException.forbidden("not_your_call", "This lead came in on a number you don't answer.");
        }
        List<Target> rows = jdbc.query("SELECT d.contact_id, d.conversation_id, d.status, c.phone, v.last_inbound_at FROM deals d "
                        + "JOIN contacts c ON c.id = d.contact_id LEFT JOIN conversations v ON v.id = d.conversation_id WHERE d.id = ?",
                (rs, i) -> {
                    if (!"open".equals(rs.getString("status"))) {
                        throw ApiException.conflict("lead_closed", "Only an open lead can be called");
                    }
                    UUID conversationId = rs.getObject("conversation_id", UUID.class);
                    if (conversationId == null) {
                        throw ApiException.conflict("no_whatsapp", "This lead has no WhatsApp conversation to call from.");
                    }
                    String digits = rs.getString("phone") == null ? "" : rs.getString("phone").replaceAll("[^0-9]", "");
                    if (digits.isEmpty()) {
                        throw ApiException.conflict("no_phone", "The customer has no phone number");
                    }
                    Timestamp last = rs.getTimestamp("last_inbound_at");
                    boolean open = last != null && clock.instant().isBefore(last.toInstant().plus(Duration.ofHours(24)));
                    return new Target(rs.getObject("contact_id", UUID.class), conversationId, sendingNumber.forConversation(conversationId), digits, open);
                }, dealId);
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        return rows.get(0);
    }

    /** A call in rings for several people; a call out concerns only the person who placed it */
    private void tell(Call c, String type, Map<String, Object> data) {
        if (c.outgoing()) {
            if (c.answeredBy() != null) {
                events.publishEvent(LiveEvent.toRep(tenant(), c.answeredBy(), type, data));
            }
        } else {
            ring(c.dealId(), type, data);
        }
    }

    // ===== Who rings =====

    /**
     * The people a call rings for: the lead's owner alone when they are online and can hear it, else every online rep of the
     * lead's number too (NumberTeam); managers always. The same people hear when it is taken or ends, so their ringing stops: with {@code stops}
     * an owner who uses the mobile app is never alone, since they may have opened the web app after the ringing began.
     */
    Set<UUID> ringFor(UUID dealId, boolean stops) {
        Set<UUID> reps = new LinkedHashSet<>();
        UUID owner = owner(dealId);
        boolean online = owner != null && online(owner);
        if (online) {
            reps.add(owner);
        }
        if (!online || !hearsAlone(owner, stops)) {
            NumberTeam.Team team = numbers.ofLead(dealId);
            reps.addAll(jdbc.queryForList("SELECT u.id FROM common.users u JOIN rep_profile p ON p.user_id = u.id "
                    + "WHERE u.tenant_id = ? AND u.role = 'REP' AND u.active AND p.status = 'ONLINE' ORDER BY u.id", UUID.class, tenant())
                    .stream().filter(team::has).toList());
        }
        return reps;
    }

    private void ring(UUID dealId, String type, Map<String, Object> data) {
        String tenant = tenant();
        for (UUID rep : ringFor(dealId, !"call.incoming".equals(type))) {
            events.publishEvent(LiveEvent.toRep(tenant, rep, type, data));
        }
        events.publishEvent(LiveEvent.toManagers(tenant, type, data));
    }

    private boolean mayAnswer(UserRef caller, UUID dealId) {
        if (caller.isManager()) {
            return true;
        }
        UUID owner = owner(dealId);
        if (caller.id().equals(owner)) {
            return true;
        }
        return numbers.ofLead(dealId).has(caller.id());
    }

    /** A call that was picked up, in or out, is the first reply, as an answered phone call is: the reply timer stops */
    private void replied(Call c, Instant now) {
        leads.recordFirstResponse(c.conversationId(), now).ifPresent(routing::stopSla);
        callbacks.answered(c.dealId(), now);
    }

    /** The person who answers an unowned lead's call takes the lead, as with an answered Exotel call */
    private void takeLead(UUID dealId, UUID to, Instant now) {
        Timestamp at = Timestamp.from(now);
        jdbc.update("UPDATE deals SET assigned_to = ?, version = version + 1, updated_at = ? WHERE id = ?", to, at, dealId);
        jdbc.update("UPDATE conversations SET assigned_agent_id = ?, updated_at = ? WHERE id = (SELECT conversation_id FROM deals WHERE id = ?)",
                to, at, dealId);
        jdbc.update("UPDATE lead_routing SET assigned_at = ?, queued_at = NULL WHERE deal_id = ?", at, dealId);
        jdbc.update("INSERT INTO assignment (tenant_id, deal_id, from_user_id, to_user_id, reason, note, created_at) "
                + "VALUES (?, ?, NULL, ?, 'CALL_ANSWERED', 'Answered the WhatsApp call', ?)", tenant(), dealId, to, at);
        events.publishEvent(LiveEvent.toRep(tenant(), to, "lead.assigned", Map.of("dealId", dealId)));
    }

    private Call find(String id, boolean lock) {
        List<Call> rows = jdbc.query("SELECT id, deal_id, conversation_id, contact_id, phone_number_id, direction, status, answered_by, answered_at "
                        + "FROM whatsapp_call WHERE id = ?" + (lock ? " FOR UPDATE" : ""),
                (rs, i) -> new Call(rs.getString("id"), rs.getObject("deal_id", UUID.class), rs.getObject("conversation_id", UUID.class),
                        rs.getObject("contact_id", UUID.class), rs.getString("phone_number_id"), rs.getString("direction"), rs.getString("status"),
                        rs.getObject("answered_by", UUID.class),
                        rs.getTimestamp("answered_at") == null ? null : rs.getTimestamp("answered_at").toInstant()),
                id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private UUID owner(UUID dealId) {
        List<UUID> rows = jdbc.queryForList("SELECT assigned_to FROM deals WHERE id = ?", UUID.class, dealId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private boolean online(UUID userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM rep_profile WHERE user_id = ? AND status = 'ONLINE')", Boolean.class, userId));
    }

    /**
     * Whether an online owner may be the only rep a call rings for. The mobile app makes a rep ONLINE for leads, but a WhatsApp call
     * rings only in the web app (plan 32, §8): an owner who uses the app must have the web app open too. One whom the app keeps
     * available while it is closed (available_until, §5.2) must also have been active a moment ago. An owner who has only ever used
     * the web app is asked nothing more than to be ONLINE.
     */
    private boolean hearsAlone(UUID owner, boolean stops) {
        if (mobileSessions.usesApp(tenant(), owner) && (stops || !hub.hasWebStream(tenant(), owner))) {
            return false;
        }
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM rep_profile WHERE user_id = ? "
                        + "AND (available_until IS NULL OR last_seen_at >= ?))",
                Boolean.class, owner, Timestamp.from(clock.instant().minus(RoutingTick.PRESENCE_TIMEOUT))));
    }

    private String token(String phoneNumberId) {
        String token = settings.accessToken(phoneNumberId);
        if (token == null || token.isBlank()) {
            throw ApiException.conflict("number_not_connected", "This WhatsApp number has no saved access token. Connect it in Settings.");
        }
        return token;
    }

    private static String profileName(JsonNode value, String from) {
        for (JsonNode c : value.path("contacts")) {
            if (from == null || from.equals(c.path("wa_id").asText(null))) {
                String name = c.path("profile").path("name").asText(null);
                if (name != null && !name.isBlank()) {
                    return name;
                }
            }
        }
        return null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isTextual() && !v.asText().isBlank() ? v.asText() : null;
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }

    /** A number that also runs in the WhatsApp Business app has no calling (plan 29, §7); the Calls features say why */
    private void refuseOnCoexistence(String phoneNumberId) {
        Boolean on = jdbc.queryForObject("SELECT coalesce(bool_or(coexistence), false) FROM whatsapp_config WHERE phone_number_id = ?",
                Boolean.class, phoneNumberId);
        if (Boolean.TRUE.equals(on)) {
            throw ApiException.conflict("calling_unavailable_coexistence",
                    "Calls are not available on a number that also runs in the WhatsApp Business app.");
        }
    }
}
