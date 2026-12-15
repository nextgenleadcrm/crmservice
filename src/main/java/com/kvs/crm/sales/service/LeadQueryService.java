package com.kvs.crm.sales.service;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.campaign.service.BroadcastLinks;
import com.kvs.crm.channel.service.SendingNumber;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The lead list ("My leads", "Queue", "All") and one lead's detail, with the 24-hour window and SLA countdown */
@Service
public class LeadQueryService {

    static final Duration SERVICE_WINDOW = Duration.ofHours(24);
    static final int MAX_PAGE_SIZE = 100;

    private static final String ROW_SQL =
            "SELECT d.id, d.title, d.status, d.channel, d.product, d.assigned_to, d.value, d.notes, d.next_follow_up_at, "
                    + "d.quantity, d.size, d.delivery_address, "
                    + "d.lost_reason, d.first_response_at, d.version, d.conversation_id, s.code AS stage, "
                    + "c.id AS contact_id, c.name AS contact_name, c.phone AS contact_phone, c.language AS contact_language, "
                    + "c.delivery_address AS contact_delivery_address, "
                    + "cv.last_message_text, cv.last_message_at, cv.last_inbound_at, lr.sla_due_at, lr.queued_at, "
                    + "d.entry_number, b.id AS branch_id, b.name AS branch_name, "
                    // The number the lead came in on, for people: its label, else its phone (docs/plans/10-multiple-numbers.md)
                    + "COALESCE(NULLIF(wn.label, ''), wn.display_phone, NULLIF(xn.label, ''), xn.exophone) AS entry_label, "
                    + "COALESCE(wn.display_phone, xn.exophone) AS entry_phone, "
                    // How many numbers of the lead's channel the tenant has: the "via" tag is shown only when there are 2 or more
                    + "CASE WHEN upper(d.channel) = 'CALL' THEN (SELECT count(*) FROM exotel_config) "
                    + "ELSE (SELECT count(*) FROM whatsapp_config) END AS number_count "
                    + "FROM deals d "
                    + "JOIN pipeline_stages s ON s.id = d.stage_id "
                    + "JOIN branch b ON b.id = d.branch_id "
                    + "JOIN contacts c ON c.id = d.contact_id "
                    + "LEFT JOIN conversations cv ON cv.id = d.conversation_id "
                    + "LEFT JOIN lead_routing lr ON lr.deal_id = d.id "
                    + "LEFT JOIN whatsapp_config wn ON wn.phone_number_id = d.entry_number "
                    + "LEFT JOIN exotel_config xn ON xn.exophone = d.entry_number ";

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final SendingNumber sendingNumber;
    private final BroadcastLinks broadcastLinks;

    public LeadQueryService(JdbcTemplate jdbc, LeadAccess access, SendingNumber sendingNumber, BroadcastLinks broadcastLinks) {
        this.jdbc = jdbc;
        this.access = access;
        this.sendingNumber = sendingNumber;
        this.broadcastLinks = broadcastLinks;
    }

    public record Page(List<Map<String, Object>> items, int page, int size) {
    }

    /**
     * scope: mine (the caller's own), queue (no owner) or all. Queue and all are for managers only.
     * Only open leads are listed.
     */
    public Page list(UserRef caller, String scope, String stage, String q, int page, int size, Instant now) {
        return list(caller, scope, stage, q, null, page, size, now);
    }

    /**
     * As above, for one branch when branchId is given. Only the branches the caller works at are listed: an admin sees
     * every branch. A branch the caller doesn't work at is refused.
     */
    public Page list(UserRef caller, String scope, String stage, String q, String branchId, int page, int size, Instant now) {
        return list(caller, scope, stage, q, branchId, null, page, size, now);
    }

    /**
     * sort "recent" orders by the last message, newest first, as WhatsApp does (the Inbox). Anything else, including
     * null, orders by SLA deadline first (the Queue), then by the last message.
     */
    public Page list(UserRef caller, String scope, String stage, String q, String branchId, String sort, int page, int size, Instant now) {
        String effectiveScope = scope == null || scope.isBlank() ? "mine" : scope;
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE d.status = 'open'");
        if (!"ADMIN".equals(caller.role())) {
            where.append(" AND d.branch_id IN (SELECT ub.branch_id FROM user_branch ub WHERE ub.user_id = CAST(? AS uuid))");
            args.add(caller.id().toString());
        }
        if (branchId != null && !branchId.isBlank()) {
            if (!"ADMIN".equals(caller.role())) {
                Integer mine = jdbc.queryForObject("SELECT count(*) FROM user_branch WHERE user_id = ? AND branch_id = CAST(? AS uuid)",
                        Integer.class, caller.id(), branchId);
                if (mine == null || mine == 0) {
                    throw ApiException.forbidden("branch_not_yours", "You don't work at that branch.");
                }
            }
            where.append(" AND d.branch_id = CAST(? AS uuid)");
            args.add(branchId);
        }
        switch (effectiveScope) {
            case "mine" -> {
                where.append(" AND d.assigned_to = ?");
                args.add(caller.id());
            }
            case "queue" -> {
                requireManagerScope(caller);
                where.append(" AND d.assigned_to IS NULL");
            }
            case "all" -> requireManagerScope(caller);
            default -> throw ApiException.badRequest("bad_scope", "scope must be mine, queue or all");
        }
        if (stage != null && !stage.isBlank()) {
            where.append(" AND s.code = ?");
            args.add(stage);
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND (c.name ILIKE ? OR c.phone LIKE ?)");
            args.add("%" + q + "%");
            args.add("%" + q + "%");
        }
        int safeSize = Math.max(1, Math.min(size, MAX_PAGE_SIZE));
        int safePage = Math.max(0, page);
        args.add(safeSize);
        args.add((long) safePage * safeSize);

        String order = "recent".equals(sort)
                ? " ORDER BY cv.last_message_at DESC NULLS LAST, lr.sla_due_at NULLS LAST"
                : " ORDER BY lr.sla_due_at NULLS LAST, cv.last_message_at DESC NULLS LAST";
        List<Map<String, Object>> rows = jdbc.query(
                ROW_SQL + where + order + " LIMIT ? OFFSET ?",
                (rs, i) -> row(rs, now), args.toArray());
        return new Page(rows, safePage, safeSize);
    }

    /** One lead, with its assignment history. A rep who does not own it gets not found. */
    /** One page of the chats imported from the phone app for this lead's contact (plan 29, §6). Newest first. */
    public record PhoneHistoryPage(long count, List<Map<String, Object>> items) {
    }

    /**
     * Imported phone-app history for the lead's contact, read-only, newest first: 50 at a time. Pass the time of the oldest row
     * already shown as {@code before} for the next page. A deleted message keeps its place but not its text.
     */
    public PhoneHistoryPage phoneHistory(UserRef caller, UUID dealId, Instant before, int limit) {
        access.requireView(caller, dealId);
        UUID contactId = jdbc.queryForObject("SELECT contact_id FROM deals WHERE id = ?", UUID.class, dealId);
        int size = Math.min(Math.max(limit, 1), 50);
        long count = jdbc.queryForObject("SELECT count(*) FROM wa_history_message WHERE contact_id = ?", Long.class, contactId);
        List<Map<String, Object>> items = jdbc.query(
                "SELECT id, direction, sent_at, content_type, "
                        + "CASE WHEN deleted_at IS NULL THEN content_text END AS content_text, "
                        + "CASE WHEN deleted_at IS NULL THEN media_id END AS media_id, edited_at, deleted_at "
                        + "FROM wa_history_message WHERE contact_id = ? AND (?::timestamptz IS NULL OR sent_at < ?::timestamptz) "
                        + "ORDER BY sent_at DESC LIMIT ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("direction", rs.getString("direction"));
                    m.put("sentAt", rs.getTimestamp("sent_at").toInstant());
                    m.put("contentType", rs.getString("content_type"));
                    m.put("contentText", rs.getString("content_text"));
                    m.put("mediaId", rs.getString("media_id"));
                    m.put("editedAt", rs.getTimestamp("edited_at") == null ? null : rs.getTimestamp("edited_at").toInstant());
                    m.put("deletedAt", rs.getTimestamp("deleted_at") == null ? null : rs.getTimestamp("deleted_at").toInstant());
                    return m;
                },
                contactId, before == null ? null : Timestamp.from(before), before == null ? null : Timestamp.from(before), size);
        return new PhoneHistoryPage(count, items);
    }

    public Map<String, Object> detail(UserRef caller, UUID dealId, Instant now) {
        access.requireView(caller, dealId);
        List<Map<String, Object>> rows = jdbc.query(ROW_SQL + " WHERE d.id = ?", (rs, i) -> row(rs, now), dealId);
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        Map<String, Object> lead = new LinkedHashMap<>(rows.get(0));
        putReplyNumber(lead);
        lead.put("history", jdbc.queryForList(
                "SELECT reason, note, from_user_id, to_user_id, created_by, created_at FROM assignment "
                        + "WHERE deal_id = ? ORDER BY created_at", dealId));
        // WhatsApp voice calls (plan 11), shown as lines in the conversation
        lead.put("calls", jdbc.queryForList("SELECT w.id, w.direction, w.status, w.created_at, w.duration_sec, u.name AS answered_by_name "
                + "FROM whatsapp_call w LEFT JOIN common.users u ON u.id = w.answered_by WHERE w.deal_id = ? ORDER BY w.created_at", dealId));
        // "From broadcast: <name>" when a broadcast reply opened it, and whether the customer opted out of broadcasts (plan 17)
        lead.put("broadcast", broadcastLinks.forLead(dealId));
        @SuppressWarnings("unchecked")
        Map<String, Object> contact = (Map<String, Object>) lead.get("contact");
        List<Timestamp> optedOut = jdbc.queryForList("SELECT opted_out_at FROM contacts WHERE id = ?", Timestamp.class, contact.get("id"));
        contact.put("optedOutAt", optedOut.isEmpty() || optedOut.get(0) == null ? null : optedOut.get(0).toInstant());
        return lead;
    }

    /**
     * The WhatsApp number a reply goes out from ("Replies go from" above the composer): its label, else its phone.
     * Null when the lead has no conversation or the tenant has no number. whatsappNumberCount lets the web app hide
     * the line when there is only one number.
     */
    private void putReplyNumber(Map<String, Object> lead) {
        lead.put("whatsappNumberCount", jdbc.queryForObject("SELECT count(*) FROM whatsapp_config", Integer.class));
        lead.put("replyNumberLabel", null);
        lead.put("replyNumberPhone", null);
        lead.put("replyNumberCoexistence", false);
        UUID conversationId = (UUID) lead.get("conversationId");
        if (conversationId == null) {
            return;
        }
        String number;
        try {
            number = sendingNumber.forConversation(conversationId);
        } catch (IllegalStateException noNumber) {
            return;
        }
        // A coexistence number also runs in the WhatsApp Business app: Cloud API calls are not offered on it (plan 29, §7)
        jdbc.query("SELECT COALESCE(NULLIF(label, ''), display_phone, phone_number_id) AS label, display_phone, coexistence "
                + "FROM whatsapp_config WHERE phone_number_id = ?", rs -> {
            lead.put("replyNumberLabel", rs.getString("label"));
            lead.put("replyNumberPhone", rs.getString("display_phone"));
            lead.put("replyNumberCoexistence", rs.getBoolean("coexistence"));
        }, number);
    }

    private void requireManagerScope(UserRef caller) {
        if (!caller.isManager()) {
            throw ApiException.forbidden("managers_only", "Only a manager can list all or queued leads");
        }
    }

    private static Map<String, Object> row(java.sql.ResultSet rs, Instant now) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getObject("id", UUID.class));
        m.put("branchId", rs.getString("branch_id"));
        m.put("branchName", rs.getString("branch_name"));
        m.put("entryNumber", rs.getString("entry_number"));
        m.put("entryLabel", rs.getString("entry_label"));
        m.put("entryPhone", rs.getString("entry_phone"));
        m.put("numberCount", rs.getInt("number_count"));
        m.put("title", rs.getString("title"));
        m.put("stage", rs.getString("stage"));
        m.put("status", rs.getString("status"));
        m.put("channel", rs.getString("channel"));
        m.put("product", rs.getString("product"));
        m.put("quantity", rs.getObject("quantity") == null ? null : rs.getInt("quantity"));
        m.put("size", rs.getString("size"));
        m.put("deliveryAddress", rs.getString("delivery_address"));
        m.put("value", rs.getBigDecimal("value"));
        m.put("notes", rs.getString("notes"));
        m.put("assignedTo", rs.getObject("assigned_to", UUID.class));
        m.put("lostReason", rs.getString("lost_reason"));
        m.put("nextFollowUpAt", instant(rs.getTimestamp("next_follow_up_at")));
        m.put("firstResponseAt", instant(rs.getTimestamp("first_response_at")));
        m.put("version", rs.getInt("version"));
        m.put("conversationId", rs.getObject("conversation_id", UUID.class));
        Map<String, Object> contact = new LinkedHashMap<>();
        contact.put("id", rs.getObject("contact_id", UUID.class));
        contact.put("name", rs.getString("contact_name"));
        contact.put("phone", rs.getString("contact_phone"));
        contact.put("language", rs.getString("contact_language"));
        contact.put("deliveryAddress", rs.getString("contact_delivery_address"));
        m.put("contact", contact);
        m.put("lastMessageText", rs.getString("last_message_text"));
        m.put("lastMessageAt", instant(rs.getTimestamp("last_message_at")));

        Instant lastInbound = instant(rs.getTimestamp("last_inbound_at"));
        m.put("windowOpen", lastInbound != null && now.isBefore(lastInbound.plus(SERVICE_WINDOW)));

        Instant sla = instant(rs.getTimestamp("sla_due_at"));
        m.put("slaDueAt", sla);
        m.put("slaSecondsLeft", sla == null ? null : Duration.between(now, sla).getSeconds());
        m.put("queued", rs.getTimestamp("queued_at") != null);
        return m;
    }

    private static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
