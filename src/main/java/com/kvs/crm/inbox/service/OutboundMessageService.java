package com.kvs.crm.inbox.service;

import com.kvs.crm.auth.service.BranchService;
import com.kvs.crm.channel.service.TemplateVariableService;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.channel.service.SendingNumber;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.channel.service.WhatsAppClient;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.sales.service.LeadService;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A rep's reply to a customer. Free-form text is allowed only inside WhatsApp's 24-hour window after the customer's last
 * message. Outside it, the rep sends an approved template from the Templates table (docs/plans/14-whatsapp-templates.md).
 */
@Service
public class OutboundMessageService {

    public static final Duration SERVICE_WINDOW = Duration.ofHours(24);

    /** The signed-in user, and their role from common.users */
    public record Caller(UUID id, String role) {
    }

    /**
     * One approved template for the send pop-up: its id, a label, the language, its category (UTILITY or MARKETING), the
     * text the customer will read, and how many times it was sent in the last 30 days (every rep, this number).
     */
    public record TemplateOption(UUID id, String name, String label, String language, String category, String preview, int sentLast30Days) {
    }

    /** How far back "most used" counts */
    static final Duration USAGE_WINDOW = Duration.ofDays(30);

    public static class ConversationNotFoundException extends RuntimeException {
    }

    public static class NotAssignedException extends RuntimeException {
    }

    public static class OutsideWindowException extends RuntimeException {
    }

    public static class UnknownTemplateException extends RuntimeException {
    }

    private record Row(UUID contactId, UUID assignedAgent, Instant lastInboundAt, String phone) {
    }

    private final JdbcTemplate jdbc;
    private final WhatsAppClient whatsapp;
    private final LeadService leads;
    private final RoutingEngine routing;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final SendingNumber sendingNumber;
    private final TemplateService templates;
    private final com.kvs.crm.automation.service.FlowEngine flows;
    private final ConversationAgent agent;

    public OutboundMessageService(JdbcTemplate jdbc, WhatsAppClient whatsapp, LeadService leads, RoutingEngine routing,
                                  TransactionTemplate tx, Clock clock, SendingNumber sendingNumber, TemplateService templates,
                                  com.kvs.crm.automation.service.FlowEngine flows, ConversationAgent agent) {
        this.agent = agent;
        this.flows = flows;
        this.sendingNumber = sendingNumber;
        this.jdbc = jdbc;
        this.whatsapp = whatsapp;
        this.leads = leads;
        this.routing = routing;
        this.tx = tx;
        this.clock = clock;
        this.templates = templates;
    }

    /** Sends text and returns the stored message's ID. The Meta call happens before the row is written. */
    public UUID sendText(UUID conversationId, Caller caller, String body) {
        Instant now = clock.instant();
        Row row = load(conversationId, caller);
        if (row.lastInboundAt() == null || now.isAfter(row.lastInboundAt().plus(SERVICE_WINDOW))) {
            throw new OutsideWindowException();
        }

        String to = digits(row.phone());
        String phoneNumberId = sendingNumber.forConversation(conversationId);

        String metaMessageId = whatsapp.sendText(phoneNumberId, to, body);
        return tx.execute(status -> store(conversationId, phoneNumberId, caller.id(), "text", body, metaMessageId, now));
    }

    /** The approved, enabled templates of the number this conversation replies from, with the text filled in for this lead */
    public List<TemplateOption> templates(UUID conversationId, Caller caller) {
        Row row = load(conversationId, caller);
        String waba = templates.wabaOf(sendingNumber.forConversation(conversationId));
        if (waba == null) {
            return List.of();
        }
        Map<String, String> sources = sources(conversationId, row.contactId(), caller);
        Map<String, Integer> sent = sentLastWindow(clock.instant());
        return templates.approvedFor(waba).stream().map(t -> {
            TemplateService.Filled filled = templates.fill(t, sources);
            return new TemplateOption(t.id(), t.name(), label(t.name()), t.language(), t.category(), filled.preview(),
                    sent.getOrDefault(t.name(), 0));
        }).toList();
    }

    /** Template sends per template name in the usage window, counted from the stored messages */
    private Map<String, Integer> sentLastWindow(Instant now) {
        Map<String, Integer> counts = new HashMap<>();
        jdbc.query("SELECT template_name, COUNT(*) AS sent FROM messages WHERE content_type = 'template' AND template_name IS NOT NULL "
                        + "AND created_at >= ? GROUP BY template_name",
                rs -> {
                    counts.put(rs.getString("template_name"), rs.getInt("sent"));
                },
                Timestamp.from(now.minus(USAGE_WINDOW)));
        return counts;
    }

    /**
     * Sends one approved template, inside or outside the 24-hour window. The text comes from the stored template and the
     * lead's values, never from the caller. Returns the stored message's ID.
     */
    public UUID sendTemplate(UUID conversationId, Caller caller, UUID templateId) {
        Instant now = clock.instant();
        Row row = load(conversationId, caller);
        String phoneNumberId = sendingNumber.forConversation(conversationId);
        String waba = templates.wabaOf(phoneNumberId);
        TemplateService.Template template = waba == null ? null : templates.sendable(templateId, waba).orElse(null);
        if (template == null) {
            throw new UnknownTemplateException();
        }
        Map<String, String> sources = sources(conversationId, row.contactId(), caller);
        if (templates.needsAppointment(template, sources)) {
            throw ApiException.badRequest("no_appointment", "This lead has no appointment coming up, so this template can't be sent");
        }
        TemplateService.Filled filled = templates.fill(template, sources);
        String to = digits(row.phone());
        String metaMessageId = whatsapp.sendTemplate(phoneNumberId, to, template.name(), template.language(), filled.params());
        return tx.execute(status -> store(conversationId, phoneNumberId, caller.id(), "template", filled.preview(), metaMessageId, now,
                template.name()));
    }

    /** The conversation, checked: it exists, and the caller owns it or is a manager or admin */
    private Row load(UUID conversationId, Caller caller) {
        List<Row> rows = jdbc.query(
                "SELECT c.contact_id, c.assigned_agent_id, c.last_inbound_at, ct.phone "
                        + "FROM conversations c JOIN contacts ct ON ct.id = c.contact_id WHERE c.id = ?",
                (rs, i) -> new Row(
                        rs.getObject("contact_id", UUID.class),
                        rs.getObject("assigned_agent_id", UUID.class),
                        rs.getTimestamp("last_inbound_at") == null ? null : rs.getTimestamp("last_inbound_at").toInstant(),
                        rs.getString("phone")),
                conversationId);
        if (rows.isEmpty()) {
            throw new ConversationNotFoundException();
        }
        Row row = rows.get(0);
        boolean manager = "MANAGER".equals(caller.role()) || "ADMIN".equals(caller.role());
        if (!manager && !caller.id().equals(row.assignedAgent())) {
            throw new NotAssignedException();
        }
        return row;
    }

    /** The lead's values for each template source: customer, product, doctor, the business and the sending rep */
    private Map<String, String> sources(UUID conversationId, UUID contactId, Caller caller) {
        Map<String, String> out = new HashMap<>();
        out.put("REP_FIRST_NAME", firstName(first(jdbc.queryForList("SELECT name FROM common.users WHERE id = ?", String.class, caller.id()))));
        out.put("CUSTOMER_FIRST_NAME", firstName(first(jdbc.queryForList("SELECT name FROM contacts WHERE id = ?", String.class, contactId))));
        out.put("PRODUCT", first(jdbc.queryForList(
                "SELECT COALESCE(s.label, d.product) FROM deals d LEFT JOIN skill s ON s.type = 'PRODUCT' AND s.code = d.product "
                        + "WHERE d.conversation_id = ? AND d.product IS NOT NULL ORDER BY d.created_at DESC LIMIT 1",
                String.class, conversationId)));
        out.put("DOCTOR", first(jdbc.queryForList(
                "SELECT doc.name FROM deals d JOIN doctor doc ON doc.id = d.doctor_id "
                        + "WHERE d.conversation_id = ? ORDER BY d.created_at DESC LIMIT 1", String.class, conversationId)));
        out.put("BUSINESS_NAME", first(jdbc.queryForList(
                "SELECT display_name FROM common.tenant_schemas WHERE tenant_id = ?", String.class, tenant())));
        java.util.List<java.util.UUID> branches = jdbc.queryForList("SELECT branch_id FROM conversations WHERE id = ?", java.util.UUID.class, conversationId);
        out.putAll(BranchService.templateValues(jdbc, branches.isEmpty() ? null : branches.get(0)));
        out.putAll(TemplateVariableService.sendValues(jdbc));
        // The next booked or confirmed appointment of this lead's deals: its time and reference for the message
        List<Map<String, Object>> next = jdbc.queryForList(
                "SELECT a.id, a.start_at FROM appointment a JOIN deals d ON d.id = a.deal_id "
                        + "WHERE d.conversation_id = ? AND a.status IN ('BOOKED','CONFIRMED') AND a.start_at >= ? "
                        + "ORDER BY a.start_at LIMIT 1", conversationId, Timestamp.from(clock.instant()));
        if (!next.isEmpty()) {
            out.put("APPOINTMENT_DATETIME", TemplateService.appointmentDateTime(((Timestamp) next.get(0).get("start_at")).toInstant()));
            out.put("APPOINTMENT_REF", TemplateService.appointmentRef((UUID) next.get(0).get("id")));
        }
        return out;
    }

    private UUID store(UUID conversationId, String phoneNumberId, UUID senderId, String contentType, String body, String metaMessageId, Instant now) {
        return store(conversationId, phoneNumberId, senderId, contentType, body, metaMessageId, now, null);
    }

    private UUID store(UUID conversationId, String phoneNumberId, UUID senderId, String contentType, String body, String metaMessageId, Instant now,
                       String templateName) {
        Timestamp at = Timestamp.from(now);
        UUID messageId = jdbc.queryForObject(
                "INSERT INTO messages (tenant_id, conversation_id, phone_number_id, sender_type, sender_id, content_type, content_text, message_id, status, created_at, template_name) "
                        + "VALUES (?, ?, ?, 'agent', ?, ?, ?, ?, 'sent', ?, ?) RETURNING id",
                UUID.class, tenant(), conversationId, phoneNumberId, senderId, contentType, body, metaMessageId, at, templateName);
        jdbc.update("UPDATE conversations SET last_message_text = ?, last_message_at = ?, last_reply_at = ?, updated_at = ? WHERE id = ?",
                body, at, at, at, conversationId);
        leads.recordFirstResponse(conversationId, now).ifPresent(routing::stopSla);
        // A rep wrote: a flow running in this conversation stops asking (plan 16)
        flows.takeOver(conversationId, now);
        agent.startOver(conversationId);
        return messageId;
    }

    /** "missed_call_callback" to "Missed call callback", for the pop-up list */
    static String label(String name) {
        String spaced = name.replace('_', ' ');
        return spaced.isEmpty() ? spaced : Character.toUpperCase(spaced.charAt(0)) + spaced.substring(1);
    }

    private static String first(List<String> values) {
        return values.isEmpty() ? null : values.get(0);
    }

    private static String firstName(String full) {
        if (full == null || full.isBlank()) {
            return null;
        }
        return full.trim().split("\\s+")[0];
    }

    private static String digits(String phone) {
        String to = phone == null ? "" : phone.replaceAll("[^0-9]", "");
        if (to.isEmpty()) {
            throw new IllegalStateException("The contact has no phone number");
        }
        return to;
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
