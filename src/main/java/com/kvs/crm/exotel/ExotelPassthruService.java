package com.kvs.crm.exotel;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.channel.service.ContactMessenger;
import com.kvs.crm.channel.service.TemplateBindings;
import com.kvs.crm.channel.service.TemplateBindings.Purpose;
import com.kvs.crm.notification.service.LiveEvent;
import com.kvs.crm.routing.service.LeadTakers;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.sales.service.CallbackTasks;
import com.kvs.crm.sales.service.LeadService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Applies one Exotel call result (the Passthru report). An answered call moves the lead to the rep who answered. A missed
 * call creates a callback task for the owner and sends the missed-call template to the customer.
 */
@Service
public class ExotelPassthruService {

    public static final Duration CALLBACK_WITHIN = Duration.ofMinutes(15);

    private final JdbcTemplate jdbc;
    private final LeadService leads;
    private final RoutingEngine routing;
    private final ContactMessenger messenger;
    private final TemplateBindings bindings;
    private final ApplicationEventPublisher events;
    private final CallbackTasks callbacks;
    private final LeadTakers takers;

    public ExotelPassthruService(JdbcTemplate jdbc, LeadService leads, RoutingEngine routing,
                                 ContactMessenger messenger, TemplateBindings bindings, ApplicationEventPublisher events,
                                 CallbackTasks callbacks, LeadTakers takers) {
        this.callbacks = callbacks;
        this.takers = takers;
        this.jdbc = jdbc;
        this.leads = leads;
        this.routing = routing;
        this.messenger = messenger;
        this.bindings = bindings;
        this.events = events;
    }

    /** Applies the report once. A repeat of the same CallSid changes nothing. Must run inside the tenant context. */
    @Transactional
    public void apply(Map<String, String> p, Instant now) {
        String callSid = p.get("CallSid");
        if (callSid == null || callSid.isBlank()) {
            return;
        }
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        String fromDigits = ExotelDialService.digits(p.get("From"));
        List<Map<String, Object>> found = jdbc.queryForList(
                "SELECT id FROM contacts WHERE phone_normalized = ? LIMIT 1", fromDigits);
        if (found.isEmpty()) {
            return; // the connect request creates the contact, so this only happens for calls we never routed
        }
        UUID contactId = (UUID) found.get(0).get("id");

        List<Map<String, Object>> open = jdbc.queryForList(
                "SELECT d.id, d.assigned_to, d.conversation_id FROM deals d JOIN pipelines pl ON pl.id = d.pipeline_id "
                        + "AND pl.code = 'LEADS' WHERE d.contact_id = ? AND d.status = 'open' LIMIT 1", contactId);
        UUID dealId = open.isEmpty() ? null : (UUID) open.get(0).get("id");
        UUID owner = open.isEmpty() ? null : (UUID) open.get(0).get("assigned_to");
        UUID conversationId = open.isEmpty() ? null : (UUID) open.get(0).get("conversation_id");

        String status = p.getOrDefault("DialCallStatus", "");
        long duration = parseLong(p.get("DialCallDuration"));
        boolean answered = "completed".equals(status) && duration > 0;
        UUID answeredBy = answered ? repByPhone(tenant, p.get("DialWhomNumber")) : null;

        int inserted = jdbc.update(
                "INSERT INTO call_log (tenant_id, deal_id, contact_id, exotel_call_sid, from_e164, answered_by, dial_status, duration_sec, started_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (exotel_call_sid) DO NOTHING",
                tenant, dealId, contactId, callSid, "+" + fromDigits, answeredBy, status, (int) duration, Timestamp.from(now));
        if (inserted == 0) {
            return; // already applied
        }

        if (answered) {
            if (dealId != null && answeredBy != null && !answeredBy.equals(owner)) {
                moveTo(tenant, dealId, owner, answeredBy, now);
            }
            leads.recordFirstResponse(conversationId, now).ifPresent(routing::stopSla);
            if (dealId != null) {
                callbacks.answered(dealId, now);
            }
            return;
        }
        if (dealId == null) {
            return;
        }
        missed(tenant, dealId, owner, conversationId, contactId, now);
    }

    private void moveTo(String tenant, UUID dealId, UUID from, UUID to, Instant now) {
        Timestamp at = Timestamp.from(now);
        jdbc.update("UPDATE deals SET assigned_to = ?, version = version + 1, updated_at = ? WHERE id = ?", to, at, dealId);
        jdbc.update("UPDATE lead_routing SET assigned_at = ?, queued_at = NULL WHERE deal_id = ?", at, dealId);
        jdbc.update("INSERT INTO assignment (tenant_id, deal_id, from_user_id, to_user_id, reason, note, created_at) "
                + "VALUES (?, ?, ?, ?, 'CALL_ANSWERED', 'Answered the call', ?)", tenant, dealId, from, to, at);
        events.publishEvent(LiveEvent.toRep(tenant, to, "lead.assigned", Map.of("dealId", dealId)));
    }

    private void missed(String tenant, UUID dealId, UUID owner, UUID conversationId, UUID contactId, Instant now) {
        jdbc.update("INSERT INTO task (tenant_id, deal_id, owner_id, type, due_at, created_at) VALUES (?, ?, ?, 'CALLBACK', ?, ?)",
                tenant, dealId, owner, Timestamp.from(now.plus(CALLBACK_WITHIN)), Timestamp.from(now));
        String firstName = jdbc.queryForObject(
                "SELECT coalesce(nullif(split_part(name, ' ', 1), ''), 'there') FROM contacts WHERE id = ?", String.class, contactId);
        try {
            // The tenant's own missed-call template (Settings -> Templates), else missed_call_callback
            String template = bindings.name(Purpose.MISSED_CALL_CALLBACK);
            String metaId = messenger.sendTemplate(contactId, template, List.of(firstName));
            if (conversationId != null) {
                messenger.recordBotMessage(conversationId, "template", template, metaId, now);
            }
        } catch (RuntimeException e) {
            // The callback task still exists for the rep. Operations sees the failure on the alert list.
            jdbc.update("INSERT INTO alert (tenant_id, type, deal_id, message, created_at) VALUES (?, 'INTEGRATION_ERROR', ?, ?, ?)",
                    tenant, dealId, "Missed-call message not sent: " + e.getMessage(), Timestamp.from(now));
        }
        if (owner != null) {
            events.publishEvent(LiveEvent.toOwnerAndManagers(tenant, owner, "call.missed", Map.of("dealId", dealId)));
        }
    }

    /** The rep whose phone answered the call, or an admin who takes leads (docs/plans/43-single-admin.md, §7.7) */
    private UUID repByPhone(String tenant, String number) {
        String digits = ExotelDialService.digits(number);
        if (digits.isEmpty()) {
            return null;
        }
        UUID rep = jdbc.queryForList(
                        "SELECT id FROM common.users WHERE tenant_id = ? AND role = 'REP' "
                                + "AND regexp_replace(phone_e164, '[^0-9]', '', 'g') = ? LIMIT 1",
                        UUID.class, tenant, digits)
                .stream().findFirst().orElse(null);
        if (rep != null) {
            return rep;
        }
        UUID admin = jdbc.queryForList(
                        "SELECT id FROM common.users WHERE tenant_id = ? AND role = 'ADMIN' AND active "
                                + "AND regexp_replace(phone_e164, '[^0-9]', '', 'g') = ? LIMIT 1",
                        UUID.class, tenant, digits)
                .stream().findFirst().orElse(null);
        return admin != null && takers.takesLeads(admin) ? admin : null;
    }

    private static long parseLong(String s) {
        try {
            return s == null ? 0 : Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
