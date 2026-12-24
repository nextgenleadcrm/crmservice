package com.kvs.crm.channel.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.kvs.core.tenancy.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Applies the events of a number that also runs in the WhatsApp Business app (docs/plans/29-whatsapp-coexistence.md, §4): the past
 * chats (history), the phone's contacts (smb_app_state_sync) and the messages the phone sends (smb_message_echoes).
 *
 * <p>Nothing here opens a lead, routes, sets or clears an SLA, or counts in KPIs: that comes with phase 3. An imported contact
 * has no consent (consent_at stays NULL), so no broadcast reaches it (AudienceQuery). The job calls this only for a number of its
 * own tenant that is on coexistence, inside the tenant's context.
 */
@Slf4j
@Service
public class CoexistenceEvents {

    static final String HISTORY = "history";
    static final String STATE_SYNC = "smb_app_state_sync";
    static final String ECHOES = "smb_message_echoes";
    /** The fields this class applies. */
    public static final Set<String> FIELDS = Set.of(HISTORY, STATE_SYNC, ECHOES);

    /** Meta's error when the business declines the history sync (plan 29, §4) */
    static final int DECLINED = 2593109;

    private static final Set<String> CONTENT_TYPES = Set.of("text", "image", "document", "audio", "video", "location", "template", "interactive");

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final com.kvs.crm.sales.service.LeadService leads;
    private final com.kvs.crm.inbox.service.ConversationAgent agent;
    private final com.kvs.crm.routing.service.RoutingEngine routing;
    private final com.kvs.crm.automation.service.FlowEngine flows;

    public CoexistenceEvents(JdbcTemplate jdbc, Clock clock, com.kvs.crm.sales.service.LeadService leads,
                             com.kvs.crm.routing.service.RoutingEngine routing, com.kvs.crm.automation.service.FlowEngine flows,
                             com.kvs.crm.inbox.service.ConversationAgent agent) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.leads = leads;
        this.agent = agent;
        this.routing = routing;
        this.flows = flows;
    }

    /** Applies one change for a number already checked by the job. Returns how many items it stored or changed. */
    public int apply(String field, String phoneNumberId, JsonNode value) {
        return switch (field) {
            case HISTORY -> history(phoneNumberId, value);
            case STATE_SYNC -> stateSync(phoneNumberId, value);
            case ECHOES -> echoes(phoneNumberId, value);
            default -> 0;
        };
    }

    /** True when the number is on coexistence in the current tenant. */
    public boolean isCoexistence(String phoneNumberId) {
        Boolean on = jdbc.queryForObject(
                "SELECT coalesce(bool_or(coexistence), false) FROM whatsapp_config WHERE phone_number_id = ?", Boolean.class, phoneNumberId);
        return Boolean.TRUE.equals(on);
    }

    // ---- history ------------------------------------------------------------------------------------------------------------

    private int history(String pnid, JsonNode value) {
        int stored = 0;
        for (JsonNode batch : value.path("history")) {
            JsonNode errors = batch.path("errors");
            if (errors.isArray() && !errors.isEmpty()) {
                for (JsonNode error : errors) {
                    int code = error.path("code").asInt(0);
                    if (code == DECLINED) {
                        setKindState(pnid, "HISTORY", "DECLINED", error.toString());
                    } else {
                        log.warn("History sync for a coexistence number reported Meta error {}", code);
                    }
                }
                continue;
            }
            int progress = Math.max(0, Math.min(100, batch.path("metadata").path("progress").asInt(0)));
            upsertKind(pnid, "HISTORY", progress >= 100 ? "DONE" : "RECEIVING", progress);
            for (JsonNode thread : batch.path("threads")) {
                String waId = digits(thread.path("id").asText(""));
                if (waId.isEmpty()) {
                    continue;
                }
                try {
                    stored += storeThread(pnid, waId, thread.path("messages"));
                } catch (RuntimeException e) {
                    // Ids only, never content: one bad thread must not hold the whole delivery back
                    log.warn("History thread not stored ({}): {}", e.getClass().getSimpleName(), waId.length());
                }
            }
        }
        return stored;
    }

    private int storeThread(String pnid, String waId, JsonNode messages) {
        UUID contact = ensureContact(waId, null, null);
        List<Object[]> rows = new ArrayList<>();
        for (JsonNode m : messages) {
            String mid = m.path("id").asText("");
            if (mid.isEmpty()) {
                continue;
            }
            String direction = waId.equals(digits(m.path("from").asText(""))) ? "in" : "out";
            String type = contentType(m.path("type").asText("text"));
            String body = "text".equals(type) ? m.path("text").path("body").asText(null) : null;
            rows.add(new Object[]{contact, pnid, mid, direction, Timestamp.from(epoch(m.path("timestamp"))), type, body});
        }
        if (rows.isEmpty()) {
            return 0;
        }
        int[] counts = jdbc.batchUpdate(
                "INSERT INTO wa_history_message (contact_id, phone_number_id, message_id, direction, sent_at, content_type, content_text) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (message_id) DO NOTHING", rows);
        return (int) Arrays.stream(counts).filter(c -> c > 0 || c == Statement.SUCCESS_NO_INFO).count();
    }

    // ---- contacts -----------------------------------------------------------------------------------------------------------

    private int stateSync(String pnid, JsonNode value) {
        int seen = 0;
        for (JsonNode s : value.path("state_sync")) {
            if (!"contact".equals(s.path("type").asText("")) || "remove".equals(s.path("action").asText(""))) {
                continue;
            }
            JsonNode c = s.path("contact");
            String digits = digits(c.path("phone_number").asText(""));
            if (digits.isEmpty()) {
                continue;
            }
            ensureContact(digits, blankToNull(c.path("full_name").asText(null)), "PHONE_CONTACTS");
            seen++;
        }
        if (seen > 0) {
            upsertKind(pnid, "CONTACTS", "RECEIVING", null);
        }
        return seen;
    }

    /** The contact with this phone number, created without consent when it is new. An existing contact is left as it is. */
    UUID ensureContact(String digits, String name, String origin) {
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("INSERT INTO contacts (tenant_id, phone, name, origin, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (phone_normalized) WHERE phone_normalized <> '' DO NOTHING", tenant, "+" + digits, name, origin, now, now);
        return jdbc.queryForObject("SELECT id FROM contacts WHERE phone_normalized = ?", UUID.class, digits);
    }

    // ---- echoes -------------------------------------------------------------------------------------------------------------

    private int echoes(String pnid, JsonNode value) {
        int stored = 0;
        for (JsonNode m : value.path("message_echoes")) {
            String mid = m.path("id").asText("");
            String to = digits(m.path("to").asText(""));
            if (mid.isEmpty() || to.isEmpty()) {
                continue;
            }
            try {
                if (storeEcho(pnid, mid, to, m)) {
                    stored++;
                }
            } catch (RuntimeException e) {
                log.warn("Echo not stored ({})", e.getClass().getSimpleName());
            }
        }
        return stored;
    }

    /**
     * Stores one message the phone sent. A message the system sent through the API is already stored under the same id, so it is
     * skipped here. Only a new row counts as a phone reply. The customer's last inbound time is never changed.
     */
    private boolean storeEcho(String pnid, String mid, String to, JsonNode m) {
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM messages WHERE message_id = ?)", Boolean.class, mid))) {
            return false;
        }
        UUID contact = ensureContact(to, null, null);
        Instant sentAt = epoch(m.path("timestamp"));
        String type = contentType(m.path("type").asText("text"));
        String body = "text".equals(type) ? m.path("text").path("body").asText(null) : null;
        List<UUID> conversation = jdbc.queryForList(
                "SELECT id FROM conversations WHERE contact_id = ? ORDER BY last_message_at DESC NULLS LAST LIMIT 1", UUID.class, contact);
        if (conversation.isEmpty()) {
            // No conversation yet: the message is kept as history, so no conversation or lead is opened for it
            return jdbc.update("INSERT INTO wa_history_message (contact_id, phone_number_id, message_id, direction, sent_at, content_type, content_text) "
                    + "VALUES (?, ?, ?, 'out', ?, ?, ?) ON CONFLICT (message_id) DO NOTHING",
                    contact, pnid, mid, Timestamp.from(sentAt), type, body) > 0;
        }
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        List<UUID> inserted = jdbc.queryForList(
                "INSERT INTO messages (tenant_id, conversation_id, phone_number_id, sender_type, content_type, content_text, message_id, status, created_at) "
                        + "VALUES (?, ?, ?, 'phone_app', ?, ?, ?, 'sent', ?) ON CONFLICT (message_id) DO NOTHING RETURNING id",
                UUID.class, tenant, conversation.get(0), pnid, type, body, mid, Timestamp.from(sentAt));
        if (inserted.isEmpty()) {
            return false;
        }
        String summary = body != null ? body : "[" + type + "]";
        Timestamp at = Timestamp.from(sentAt);
        jdbc.update("UPDATE conversations SET last_reply_at = GREATEST(last_reply_at, ?), last_message_at = GREATEST(last_message_at, ?), "
                + "last_message_text = CASE WHEN last_message_at IS NULL OR last_message_at <= ? THEN ? ELSE last_message_text END, "
                + "updated_at = now() WHERE id = ?", at, at, at, summary, conversation.get(0));
        // A phone reply is a real first reply (plan 29, §5): it stops the SLA clock like a rep's reply, and a flow the phone
        // has taken over ends, so the customer is not asked the flow's next question after a person answered
        leads.recordFirstResponse(conversation.get(0), sentAt).ifPresent(routing::stopSla);
        flows.takeOverFromPhone(conversation.get(0), sentAt);
        agent.startOver(conversation.get(0));
        return true;
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------------

    private void upsertKind(String pnid, String kind, String state, Integer progress) {
        jdbc.update("INSERT INTO phone_sync (phone_number_id, kind, state, progress, done_at) VALUES (?, ?, ?, ?, "
                + "CASE WHEN ? = 'DONE' THEN now() ELSE NULL END) "
                + "ON CONFLICT (phone_number_id, kind) DO UPDATE SET "
                + "state = CASE WHEN phone_sync.state IN ('DONE','DECLINED','EXPIRED') THEN phone_sync.state ELSE EXCLUDED.state END, "
                + "progress = GREATEST(phone_sync.progress, EXCLUDED.progress), "
                + "done_at = CASE WHEN EXCLUDED.state = 'DONE' AND phone_sync.state <> 'EXPIRED' THEN now() ELSE phone_sync.done_at END",
                pnid, kind, state, progress, state);
    }

    private void setKindState(String pnid, String kind, String state, String errorJson) {
        jdbc.update("INSERT INTO phone_sync (phone_number_id, kind, state, last_error) VALUES (?, ?, ?, CAST(? AS jsonb)) "
                + "ON CONFLICT (phone_number_id, kind) DO UPDATE SET state = EXCLUDED.state, last_error = EXCLUDED.last_error "
                + "WHERE phone_sync.state <> 'EXPIRED'", pnid, kind, state, errorJson);
    }

    private static String contentType(String type) {
        return CONTENT_TYPES.contains(type) ? type : "text";
    }

    private Instant epoch(JsonNode seconds) {
        String text = seconds.asText("");
        try {
            return Instant.ofEpochSecond(Long.parseLong(text));
        } catch (NumberFormatException e) {
            return clock.instant();
        }
    }

    static String digits(String text) {
        return text == null ? "" : text.replaceAll("[^0-9]", "");
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
