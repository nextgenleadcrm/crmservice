package com.kvs.crm.contact.service;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.channel.service.PhoneHistory;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.campaign.service.BroadcastLinks;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The contacts view for managers and admins (docs/plans/ contacts). A manager sees the contacts that have a conversation
 * at a branch they work at; an admin sees every branch. Reps are refused.
 */
@Service
public class ContactQueryService {

    /** The list is capped; the page sorts and pages what comes back. */
    static final int LIST_CAP = 500;

    private static final String SCOPE_CV = " AND cv.branch_id IN (SELECT ub.branch_id FROM user_branch ub WHERE ub.user_id = CAST(? AS uuid))";
    private static final String SCOPE_DEAL = " AND d.branch_id IN (SELECT ub.branch_id FROM user_branch ub WHERE ub.user_id = CAST(? AS uuid))";

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final BroadcastLinks broadcastLinks;
    private final PhoneHistory history;

    public ContactQueryService(JdbcTemplate jdbc, LeadAccess access, BroadcastLinks broadcastLinks,
                                PhoneHistory history) {
        this.broadcastLinks = broadcastLinks;
        this.history = history;
        this.jdbc = jdbc;
        this.access = access;
    }

    /**
     * The contacts, latest message first, so the cap keeps the most recent ones. Each has its open leads (product, stage
     * code, owner) at the branches the caller works at, newest first.
     *
     * @param consent "yes" (consented, i.e. the customer has written to us), "no", or blank for all
     * @param branchId one branch, or blank for every branch the caller works at
     */
    public List<Map<String, Object>> list(UserRef caller, String q, String branchId, String consent) {
        access.requireManager(caller);
        boolean all = caller.isAdmin();
        String cvScope = all ? "" : SCOPE_CV;
        String dScope = all ? "" : SCOPE_DEAL;

        List<Object> args = new ArrayList<>();
        // The select list is first in the SQL, so its parameters come first
        if (!all) {
            for (int i = 0; i < 4; i++) {
                args.add(caller.id().toString());
            }
        }
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        if (!all) {
            where.append(" AND EXISTS (SELECT 1 FROM conversations cvs WHERE cvs.contact_id = c.id"
                    + " AND cvs.branch_id IN (SELECT ub.branch_id FROM user_branch ub WHERE ub.user_id = CAST(? AS uuid)))");
            args.add(caller.id().toString());
        }
        if (branchId != null && !branchId.isBlank()) {
            if (!all) {
                Integer mine = jdbc.queryForObject("SELECT count(*) FROM user_branch WHERE user_id = ? AND branch_id = CAST(? AS uuid)",
                        Integer.class, caller.id(), branchId);
                if (mine == null || mine == 0) {
                    throw ApiException.forbidden("branch_not_yours", "You don't work at that branch.");
                }
            }
            where.append(" AND EXISTS (SELECT 1 FROM conversations cvb WHERE cvb.contact_id = c.id AND cvb.branch_id = CAST(? AS uuid))");
            args.add(branchId);
        }
        if (consent != null && !consent.isBlank()) {
            switch (consent) {
                case "yes" -> where.append(" AND c.consent_at IS NOT NULL");
                case "no" -> where.append(" AND c.consent_at IS NULL");
                default -> throw ApiException.badRequest("bad_consent", "consent must be yes or no");
            }
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND (c.name ILIKE ? OR c.phone ILIKE ?)");
            args.add("%" + q.trim() + "%");
            args.add("%" + q.trim() + "%");
        }

        String sql = "SELECT c.id, c.name, c.phone, c.city, c.language, c.consent_at, "
                + "(SELECT max(cv.last_message_at) FROM conversations cv WHERE cv.contact_id = c.id" + cvScope + ") AS last_message_at, "
                + "(SELECT count(*) FROM deals d WHERE d.contact_id = c.id AND d.status = 'open'" + dScope + ") AS open_leads, "
                + "(SELECT string_agg(DISTINCT b.name, ', ') FROM conversations cv JOIN branch b ON b.id = cv.branch_id "
                + "WHERE cv.contact_id = c.id" + cvScope + ") AS branch_names, "
                + "(SELECT string_agg(DISTINCT u.name, ', ') FROM deals d JOIN common.users u ON u.id = d.assigned_to "
                + "WHERE d.contact_id = c.id AND d.status = 'open'" + dScope + ") AS owner_names "
                + "FROM contacts c" + where
                + " ORDER BY last_message_at DESC NULLS LAST, lower(c.name) NULLS LAST, c.phone LIMIT " + LIST_CAP;
        List<Map<String, Object>> rows = jdbc.query(sql, (rs, i) -> listRow(rs), args.toArray());
        addOpenLeads(rows, all ? null : caller.id().toString());
        return rows;
    }

    /** Puts "leads" on each row with one query for the whole list; me is null for an admin, who sees every branch */
    private void addOpenLeads(List<Map<String, Object>> rows, String me) {
        if (rows.isEmpty()) {
            return;
        }
        Map<UUID, List<Map<String, Object>>> byContact = new HashMap<>();
        for (Map<String, Object> row : rows) {
            List<Map<String, Object>> leads = new ArrayList<>();
            row.put("leads", leads);
            byContact.put((UUID) row.get("id"), leads);
        }
        String ids = byContact.keySet().stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
        jdbc.query("SELECT d.contact_id, d.id, d.product, s.code AS stage, d.assigned_to, u.name AS owner_name "
                        + "FROM deals d JOIN pipeline_stages s ON s.id = d.stage_id "
                        + "LEFT JOIN common.users u ON u.id = d.assigned_to "
                        + "WHERE d.status = 'open' AND d.contact_id = ANY (CAST(? AS uuid[]))" + (me == null ? "" : SCOPE_DEAL)
                        + " ORDER BY d.created_at DESC, d.id",
                (RowCallbackHandler) rs -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("product", rs.getString("product"));
                    m.put("stage", rs.getString("stage"));
                    m.put("ownerId", rs.getObject("assigned_to", UUID.class));
                    m.put("ownerName", rs.getString("owner_name"));
                    byContact.get(rs.getObject("contact_id", UUID.class)).add(m);
                }, me == null ? new Object[]{ids} : new Object[]{ids, me});
    }

    /** The phone-app history of a contact, for the contact pop-up (plan 29, §6). Same visibility as the contact itself. */
    public PhoneHistory.Page phoneHistory(UserRef caller, UUID contactId, Instant before, int limit) {
        access.requireManager(caller);
        if (!caller.isAdmin()) {
            Integer visible = jdbc.queryForObject("SELECT count(*) FROM conversations cv WHERE cv.contact_id = ?" + SCOPE_CV,
                    Integer.class, contactId, caller.id().toString());
            if (visible == null || visible == 0) {
                throw ApiException.notFound();
            }
        }
        return history.page(contactId, before, limit);
    }

    /** One contact, with its conversations, open leads, template sends and calls at the branches the caller works at. */
    public Map<String, Object> detail(UserRef caller, UUID contactId) {
        access.requireManager(caller);
        boolean all = caller.isAdmin();
        Object me = caller.id().toString();

        List<Map<String, Object>> rows = jdbc.query(
                "SELECT id, name, phone, city, language, email, consent_at, opted_out_at, origin, created_at FROM contacts WHERE id = ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("name", rs.getString("name"));
                    m.put("phone", rs.getString("phone"));
                    m.put("city", rs.getString("city"));
                    m.put("language", rs.getString("language"));
                    m.put("email", rs.getString("email"));
                    m.put("consentAt", instant(rs, "consent_at"));
                    m.put("optedOutAt", instant(rs, "opted_out_at"));
                    m.put("origin", rs.getString("origin"));
                    m.put("createdAt", instant(rs, "created_at"));
                    return m;
                }, contactId);
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        if (!all) {
            Integer visible = jdbc.queryForObject("SELECT count(*) FROM conversations cv WHERE cv.contact_id = ?" + SCOPE_CV,
                    Integer.class, contactId, me);
            if (visible == null || visible == 0) {
                throw ApiException.notFound();
            }
        }

        Map<String, Object> contact = new LinkedHashMap<>(rows.get(0));
        String cvScope = all ? "" : SCOPE_CV;
        String dScope = all ? "" : SCOPE_DEAL;

        contact.put("conversations", jdbc.query(
                "SELECT cv.id, cv.branch_id, b.name AS branch_name, cv.status, cv.last_message_at, cv.last_message_text "
                        + "FROM conversations cv JOIN branch b ON b.id = cv.branch_id WHERE cv.contact_id = ?" + cvScope
                        + " ORDER BY cv.last_message_at DESC NULLS LAST",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("branchId", rs.getObject("branch_id", UUID.class));
                    m.put("branchName", rs.getString("branch_name"));
                    m.put("status", rs.getString("status"));
                    m.put("lastMessageAt", instant(rs, "last_message_at"));
                    m.put("lastMessageText", rs.getString("last_message_text"));
                    return m;
                }, args(contactId, me, all)));

        contact.put("openLeads", jdbc.query(
                "SELECT d.id, d.title, d.product, d.channel, d.created_at, s.name AS stage, s.code AS stage_code, b.name AS branch_name, "
                        + "d.assigned_to, u.name AS owner_name "
                        + "FROM deals d JOIN pipeline_stages s ON s.id = d.stage_id JOIN branch b ON b.id = d.branch_id "
                        + "LEFT JOIN common.users u ON u.id = d.assigned_to "
                        + "WHERE d.contact_id = ? AND d.status = 'open'" + dScope + " ORDER BY d.created_at DESC",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("title", rs.getString("title"));
                    m.put("product", rs.getString("product"));
                    m.put("channel", rs.getString("channel"));
                    m.put("createdAt", instant(rs, "created_at"));
                    m.put("stage", rs.getString("stage"));
                    m.put("stageCode", rs.getString("stage_code"));
                    m.put("branchName", rs.getString("branch_name"));
                    m.put("ownerId", rs.getObject("assigned_to", UUID.class));
                    m.put("ownerName", rs.getString("owner_name"));
                    return m;
                }, args(contactId, me, all)));

        contact.put("templateSends", jdbc.query(
                "SELECT m.template_name, m.status, m.created_at FROM messages m "
                        + "JOIN conversations cv ON cv.id = m.conversation_id "
                        + "WHERE cv.contact_id = ? AND m.content_type = 'template' AND m.sender_type <> 'customer'" + cvScope
                        + " ORDER BY m.created_at DESC LIMIT 10",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("templateName", rs.getString("template_name"));
                    m.put("status", rs.getString("status"));
                    m.put("createdAt", instant(rs, "created_at"));
                    return m;
                }, args(contactId, me, all)));

        // Calls are tied to a lead, so a manager sees only the calls on leads at their branches
        String callScope = all ? "" : " AND l.deal_id IN (SELECT d.id FROM deals d WHERE d.branch_id IN "
                + "(SELECT ub.branch_id FROM user_branch ub WHERE ub.user_id = CAST(? AS uuid)))";
        contact.put("calls", jdbc.query(
                "SELECT l.started_at, l.dial_status, l.duration_sec, l.from_e164, u.name AS answered_by_name FROM call_log l "
                        + "LEFT JOIN common.users u ON u.id = l.answered_by WHERE l.contact_id = ?" + callScope
                        + " ORDER BY l.started_at DESC LIMIT 10",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("startedAt", instant(rs, "started_at"));
                    m.put("dialStatus", rs.getString("dial_status"));
                    m.put("durationSec", rs.getObject("duration_sec"));
                    m.put("fromE164", rs.getString("from_e164"));
                    m.put("answeredByName", rs.getString("answered_by_name"));
                    return m;
                }, all ? new Object[]{contactId} : new Object[]{contactId, me}));
        // The last 5 broadcasts, for Recent activity (plan 17); managers see every broadcast, as on the Broadcasts page
        contact.put("broadcasts", broadcastLinks.recentForContact(contactId, 5));
        return contact;
    }

    private static Object[] args(UUID contactId, Object me, boolean all) {
        return all ? new Object[]{contactId} : new Object[]{contactId, me};
    }

    private static Map<String, Object> listRow(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getObject("id", UUID.class));
        m.put("name", rs.getString("name"));
        m.put("phone", rs.getString("phone"));
        m.put("city", rs.getString("city"));
        m.put("language", rs.getString("language"));
        m.put("consentAt", instant(rs, "consent_at"));
        m.put("lastMessageAt", instant(rs, "last_message_at"));
        m.put("openLeads", rs.getInt("open_leads"));
        m.put("branchNames", rs.getString("branch_names"));
        m.put("ownerNames", rs.getString("owner_names"));
        return m;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }
}
