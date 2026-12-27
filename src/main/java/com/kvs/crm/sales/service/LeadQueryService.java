package com.kvs.crm.sales.service;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.campaign.service.BroadcastLinks;
import com.kvs.crm.channel.service.PhoneHistory;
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

    /** The number a lead came in on, for people: its label, else its phone. Needs the joins wn and xn of ROW_SQL. */
    static final String ENTRY_LABEL = "COALESCE(NULLIF(wn.label, ''), wn.display_phone, NULLIF(xn.label, ''), xn.exophone)";
    /** The value of entryNumber that asks for the leads that came in on no known number */
    public static final String NO_NUMBER = "none";

    /** A possible emergency stays on top whatever the column sort: the next free rep gets it first, too */
    private static final String EMERGENCY_FIRST = "CASE WHEN cv.ai_handoff_reason = 'emergency' THEN 0 ELSE 1 END";

    /**
     * The Queue's columns as sort keys, ascending then descending. Empty values go last either way, and ties go to the
     * shortest wait. "waiting" ascending is the shortest wait first, which is the newest message.
     */
    private static final Map<String, String[]> COLUMN_ORDER = Map.of(
            "waiting", new String[] {"cv.last_message_at DESC NULLS LAST", "cv.last_message_at ASC NULLS LAST"},
            "customer", both("lower(NULLIF(c.name, ''))"),
            // WhatsApp and calls apart, then by the number's label, so a number's leads come together
            "channel", new String[] {"upper(d.channel) ASC, lower(" + ENTRY_LABEL + ") ASC NULLS LAST",
                    "upper(d.channel) DESC, lower(" + ENTRY_LABEL + ") DESC NULLS LAST"},
            "bot", both("NULLIF(lower(concat_ws(' ', c.language, d.product)), '')"),
            "last", both("lower(NULLIF(cv.last_message_text, ''))"));

    private static String[] both(String expression) {
        return new String[] {expression + " ASC NULLS LAST", expression + " DESC NULLS LAST"};
    }

    private static final String ROW_SQL =
            "SELECT d.id, d.title, d.status, d.channel, d.product, d.assigned_to, d.value, d.notes, d.next_follow_up_at, "
                    + "d.quantity, d.size, d.delivery_address, "
                    + "d.lost_reason, d.first_response_at, d.version, d.conversation_id, s.code AS stage, "
                    + "c.id AS contact_id, c.name AS contact_name, c.phone AS contact_phone, c.language AS contact_language, "
                    + "c.delivery_address AS contact_delivery_address, "
                    + "cv.last_message_text, cv.last_message_at, cv.last_inbound_at, cv.ai_reply_count, cv.ai_paused, cv.ai_handoff_reason, lr.sla_due_at, lr.queued_at, "
                    // Not from the conversation's times: the bot can answer in the same instant, and then its answer is the last one
                    + "(SELECT m.sender_type FROM messages m WHERE m.conversation_id = d.conversation_id "
                    + "ORDER BY m.created_at DESC, (m.sender_type = 'customer') LIMIT 1) AS last_sender, "
                    + "d.entry_number, b.id AS branch_id, b.name AS branch_name, "
                    // The oldest open call-back (CallbackTasks), for Tasks. A call lead nobody answered and with no
                    // missed-call row yet is one too, unless it has a follow-up date: the rule the apps had before callbackAt
                    + "COALESCE((SELECT min(t.created_at) FROM task t WHERE t.deal_id = d.id AND t.type = 'CALLBACK' AND t.done_at IS NULL), "
                    + "CASE WHEN upper(d.channel) = 'CALL' AND d.first_response_at IS NULL AND d.next_follow_up_at IS NULL "
                    + "AND NOT EXISTS (SELECT 1 FROM task t WHERE t.deal_id = d.id AND t.type = 'CALLBACK') THEN d.created_at END) AS callback_at, "
                    // The number the lead came in on, for people: its label, else its phone (docs/plans/10-multiple-numbers.md)
                    + ENTRY_LABEL + " AS entry_label, "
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
    private final PhoneHistory history;
    private final SendingNumber sendingNumber;
    private final BroadcastLinks broadcastLinks;

    public LeadQueryService(JdbcTemplate jdbc, LeadAccess access, SendingNumber sendingNumber, BroadcastLinks broadcastLinks,
                            PhoneHistory history) {
        this.jdbc = jdbc;
        this.access = access;
        this.history = history;
        this.sendingNumber = sendingNumber;
        this.broadcastLinks = broadcastLinks;
    }

    /** One page of leads, and how many leads match in all (the pager's total) */
    public record Page(List<Map<String, Object>> items, int page, int size, long total) {
    }

    /**
     * What a lead list asks for. entryNumber keeps the leads that came in on that WhatsApp number (its Phone Number ID) or
     * ExoPhone, or on none ({@link #NO_NUMBER}). dir ("asc", the default, or "desc") goes with a column sort.
     */
    public record ListQuery(String scope, String stage, String q, String branchId, String entryNumber, String sort, String dir,
                            int page, int size) {
    }

    /** How many listed leads came in on one number, for the Queue's number chips. entryNumber is null for none. */
    public record EntryNumberCount(String entryNumber, String channel, String label, String phone, long count) {
    }

    /** The where clause of a list and its parameters */
    private record Filter(String sql, List<Object> args) {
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

    public Page list(UserRef caller, String scope, String stage, String q, String branchId, String sort, int page, int size, Instant now) {
        return list(caller, new ListQuery(scope, stage, q, branchId, null, sort, null, page, size), now);
    }

    /**
     * sort "recent" orders by the last message, newest first, as WhatsApp does (the Inbox). A Queue column (waiting,
     * customer, channel, bot, last) orders by that column in dir, with a possible emergency on top. Anything else,
     * including null, orders by SLA deadline first, then by the last message: old apps send no sort and keep that order.
     */
    public Page list(UserRef caller, ListQuery query, Instant now) {
        Filter filter = filter(caller, query.scope(), query.stage(), query.q(), query.branchId(), query.entryNumber());
        int safeSize = Math.max(1, Math.min(query.size(), MAX_PAGE_SIZE));
        int safePage = Math.max(0, query.page());
        List<Object> args = new ArrayList<>(filter.args());
        args.add(safeSize);
        args.add((long) safePage * safeSize);

        String[] column = query.sort() == null ? null : COLUMN_ORDER.get(query.sort());
        String order;
        if (column != null) {
            order = " ORDER BY " + EMERGENCY_FIRST + ", " + column["desc".equalsIgnoreCase(query.dir()) ? 1 : 0]
                    + ", cv.last_message_at DESC NULLS LAST, d.id";
        } else if ("recent".equals(query.sort())) {
            // d.id last: it is unique, so a client reading page by page never gets a lead twice or misses one
            order = " ORDER BY cv.last_message_at DESC NULLS LAST, lr.sla_due_at NULLS LAST, d.id";
        } else {
            order = " ORDER BY lr.sla_due_at NULLS LAST, cv.last_message_at DESC NULLS LAST, d.id";
        }
        List<Map<String, Object>> rows = jdbc.query(
                ROW_SQL + filter.sql() + order + " LIMIT ? OFFSET ?",
                (rs, i) -> row(rs, now), args.toArray());
        Long total = jdbc.queryForObject("SELECT count(*) FROM deals d JOIN pipeline_stages s ON s.id = d.stage_id "
                + "JOIN branch b ON b.id = d.branch_id JOIN contacts c ON c.id = d.contact_id" + filter.sql(), Long.class, filter.args().toArray());
        return new Page(rows, safePage, safeSize, total == null ? 0 : total);
    }

    /**
     * How many leads of the list came in on each number, most first, with the same scope, branch and access rules as
     * the list. A number removed from Settings keeps its count with no label and no phone.
     */
    public List<EntryNumberCount> entryNumbers(UserRef caller, String scope, String branchId) {
        Filter filter = filter(caller, scope, null, null, branchId, null);
        return jdbc.query("SELECT d.entry_number, "
                        + "CASE WHEN wn.phone_number_id IS NOT NULL THEN 'WHATSAPP' WHEN xn.exophone IS NOT NULL THEN 'CALL' END AS channel, "
                        + ENTRY_LABEL + " AS label, COALESCE(wn.display_phone, xn.exophone) AS phone, count(*) AS n "
                        + "FROM deals d JOIN pipeline_stages s ON s.id = d.stage_id JOIN branch b ON b.id = d.branch_id "
                        + "JOIN contacts c ON c.id = d.contact_id "
                        + "LEFT JOIN whatsapp_config wn ON wn.phone_number_id = d.entry_number "
                        + "LEFT JOIN exotel_config xn ON xn.exophone = d.entry_number"
                        + filter.sql() + " GROUP BY 1, 2, 3, 4 ORDER BY n DESC, lower(" + ENTRY_LABEL + ") NULLS LAST",
                (rs, i) -> new EntryNumberCount(rs.getString("entry_number"), rs.getString("channel"), rs.getString("label"),
                        rs.getString("phone"), rs.getLong("n")),
                filter.args().toArray());
    }

    private Filter filter(UserRef caller, String scope, String stage, String q, String branchId, String entryNumber) {
        String effectiveScope = scope == null || scope.isBlank() ? "mine" : scope;
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE d.status = 'open'");
        // A manager's lists keep to the branches they work at. A rep sees every lead they own, whatever its branch: leads reach
        // a rep by number (docs/plans/35-number-routing.md). The scopes below let a rep ask for nothing else.
        boolean byBranch = !"ADMIN".equals(caller.role()) && caller.isManager();
        if (byBranch) {
            where.append(" AND d.branch_id IN (SELECT ub.branch_id FROM user_branch ub WHERE ub.user_id = CAST(? AS uuid))");
            args.add(caller.id().toString());
        }
        if (branchId != null && !branchId.isBlank()) {
            if (byBranch) {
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
        if (NO_NUMBER.equals(entryNumber)) {
            where.append(" AND d.entry_number IS NULL");
        } else if (entryNumber != null && !entryNumber.isBlank()) {
            where.append(" AND d.entry_number = ?");
            args.add(entryNumber.trim());
        }
        return new Filter(where.toString(), args);
    }

    /** One lead, with its assignment history. A rep who does not own it gets not found. */
    /** The phone-app history band of a lead's contact (plan 29, §6). Read only, newest first, 50 at a time. */
    public PhoneHistory.Page phoneHistory(UserRef caller, UUID dealId, Instant before, int limit) {
        access.requireView(caller, dealId);
        UUID contactId = jdbc.queryForObject("SELECT contact_id FROM deals WHERE id = ?", UUID.class, dealId);
        return history.page(contactId, before, limit);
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
        m.put("callbackAt", instant(rs.getTimestamp("callback_at")));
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
        // A rep, the bot, the AI or the phone app wrote last, not the customer
        String lastSender = rs.getString("last_sender");
        m.put("lastMessageFromUs", lastSender != null && !"customer".equals(lastSender));
        m.put("windowOpen", lastInbound != null && now.isBefore(lastInbound.plus(SERVICE_WINDOW)));

        Instant sla = instant(rs.getTimestamp("sla_due_at"));
        m.put("slaDueAt", sla);
        m.put("slaSecondsLeft", sla == null ? null : Duration.between(now, sla).getSeconds());
        m.put("queued", rs.getTimestamp("queued_at") != null);
        // The AI agent on this lead (plan 21, phase 4): its replies while the lead waits, and why it gave the lead to a person
        m.put("aiReplies", rs.getInt("ai_reply_count"));
        m.put("aiPaused", rs.getBoolean("ai_paused"));
        m.put("aiHandoffReason", rs.getString("ai_handoff_reason"));
        return m;
    }

    private static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
