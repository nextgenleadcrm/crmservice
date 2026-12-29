package com.kvs.crm.contact.service;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.channel.service.PhoneHistory;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.campaign.service.BroadcastLinks;
import com.kvs.crm.sales.service.LeadQueryService;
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

    /** The list the mobile app reads is capped; the web Contacts page asks for one page at a time (see page). */
    static final int LIST_CAP = 500;
    /** Rows per page of the Contacts page: the most one request returns */
    static final int PAGE_SIZE = 25;
    /** The tabs of the Contacts page, the same keys as the web app's FILTERS */
    static final List<String> TABS = List.of("all", "openLead", "noOwner", "consented", "notYet");

    /**
     * One page of the Contacts list. items: at most 25 contacts of the tab; total: how many the tab holds; counts: how many
     * each tab holds (for the same search and branch); page and pages: where this page is.
     */
    public record ContactPage(List<Map<String, Object>> items, int total, int page, int pages, Map<String, Integer> counts) {
    }

    /** The value of entryNumber that asks for the contacts whose leads came in on no known number */
    private static final String NO_NUMBER = LeadQueryService.NO_NUMBER;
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
        StringBuilder where = baseWhere(caller, branchId, null, q, args);
        if (consent != null && !consent.isBlank()) {
            switch (consent) {
                case "yes" -> where.append(" AND c.consent_at IS NOT NULL");
                case "no" -> where.append(" AND c.consent_at IS NULL");
                default -> throw ApiException.badRequest("bad_consent", "consent must be yes or no");
            }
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

    /** A registered business number for the Contacts filter: a WhatsApp number or an ExoPhone, as Settings lists them */
    public record BusinessNumber(String entryNumber, String channel, String label, String phone) {
    }

    /** The numbers the business has registered. Managers only; the same numbers for every branch. */
    public List<BusinessNumber> numbers(UserRef caller) {
        access.requireManager(caller);
        return jdbc.query("SELECT wn.phone_number_id AS entry_number, 'WHATSAPP' AS channel, "
                        + "COALESCE(NULLIF(wn.label, ''), wn.display_phone) AS label, wn.display_phone AS phone FROM whatsapp_config wn "
                        + "UNION ALL SELECT xn.exophone, 'CALL', COALESCE(NULLIF(xn.label, ''), xn.exophone), xn.exophone FROM exotel_config xn "
                        + "ORDER BY label",
                (rs, i) -> new BusinessNumber(rs.getString("entry_number"), rs.getString("channel"), rs.getString("label"), rs.getString("phone")));
    }

    /** One page of the Contacts page for every number */
    public ContactPage page(UserRef caller, String q, String branchId, String tab, String sort, String dir, int page) {
        return page(caller, q, branchId, null, tab, sort, dir, page);
    }

    /** Every contact of the tab for every number: the CSV download without the number filter */
    public List<Map<String, Object>> export(UserRef caller, String q, String branchId, String tab, String sort, String dir) {
        return export(caller, q, branchId, null, tab, sort, dir);
    }

    /** One page of the Contacts page: the rows of the tab, 25 at a time, with the count of every tab for the same search and number */
    public ContactPage page(UserRef caller, String q, String branchId, String entryNumber, String tab, String sort, String dir, int page) {
        access.requireManager(caller);
        String current = tabOf(tab);
        Map<String, Integer> counts = counts(caller, q, branchId, entryNumber);
        int total = counts.get(current);
        int pages = Math.max(1, (total + PAGE_SIZE - 1) / PAGE_SIZE);
        int at = Math.max(1, page);
        long offset = (long) (at - 1) * PAGE_SIZE;
        List<Map<String, Object>> items = rows(caller, q, branchId, entryNumber, current, sort, dir, " LIMIT " + PAGE_SIZE + " OFFSET " + offset);
        return new ContactPage(items, total, at, pages, counts);
    }

    /** Every contact of the tab for the search, branch and sort, not cut into pages: the CSV download */
    public List<Map<String, Object>> export(UserRef caller, String q, String branchId, String entryNumber, String tab, String sort, String dir) {
        access.requireManager(caller);
        return rows(caller, q, branchId, entryNumber, tabOf(tab), sort, dir, "");
    }

    private static String tabOf(String tab) {
        return TABS.contains(tab) ? tab : "all";
    }

    /** The search, the branch and what the caller may see; the parameters go into args in the order of the SQL */
    private StringBuilder baseWhere(UserRef caller, String branchId, String entryNumber, String q, List<Object> args) {
        boolean all = caller.isAdmin();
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
        if (entryNumber != null && !entryNumber.isBlank()) {
            // The contacts with a lead that came in on this number (deals.entry_number, as the queue's number chips)
            if (NO_NUMBER.equals(entryNumber)) {
                where.append(" AND EXISTS (SELECT 1 FROM deals dn WHERE dn.contact_id = c.id AND (dn.entry_number IS NULL OR dn.entry_number = ''))");
            } else {
                where.append(" AND EXISTS (SELECT 1 FROM deals dn WHERE dn.contact_id = c.id AND dn.entry_number = ?)");
                args.add(entryNumber);
            }
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND (c.name ILIKE ? OR c.phone ILIKE ?)");
            args.add("%" + q.trim() + "%");
            args.add("%" + q.trim() + "%");
        }
        return where;
    }

    /** An open lead of the contact, at a branch the caller works at (not for an admin), that also meets the extra condition */
    private static String openDeal(boolean all, String extra) {
        return "EXISTS (SELECT 1 FROM deals d WHERE d.contact_id = c.id AND d.status = 'open'" + (all ? "" : SCOPE_DEAL) + extra + ")";
    }

    /** How many contacts each tab holds for the search and branch: one query, the tabs as FILTER counts */
    private Map<String, Integer> counts(UserRef caller, String q, String branchId, String entryNumber) {
        boolean all = caller.isAdmin();
        String me = caller.id().toString();
        List<Object> args = new ArrayList<>();
        String select = "SELECT count(*) AS n_all, "
                + "count(*) FILTER (WHERE " + openDeal(all, "") + ") AS n_open_lead, "
                + "count(*) FILTER (WHERE " + openDeal(all, " AND d.assigned_to IS NULL") + ") AS n_no_owner, "
                + "count(*) FILTER (WHERE c.consent_at IS NOT NULL) AS n_consented, "
                + "count(*) FILTER (WHERE c.consent_at IS NULL) AS n_not_yet "
                + "FROM contacts c";
        if (!all) {
            args.add(me);
            args.add(me);
        }
        StringBuilder where = baseWhere(caller, branchId, entryNumber, q, args);
        return jdbc.queryForObject(select + where, (rs, i) -> {
            Map<String, Integer> counts = new LinkedHashMap<>();
            counts.put("all", rs.getInt("n_all"));
            counts.put("openLead", rs.getInt("n_open_lead"));
            counts.put("noOwner", rs.getInt("n_no_owner"));
            counts.put("consented", rs.getInt("n_consented"));
            counts.put("notYet", rs.getInt("n_not_yet"));
            return counts;
        }, args.toArray());
    }

    /**
     * The rows of one tab, sorted as the columns of the page sort them (dir asc is the page's first order: newest message,
     * A to Z, leads nobody owns first), with the open leads on each. limit is "" for every row, or a LIMIT/OFFSET clause.
     */
    private List<Map<String, Object>> rows(UserRef caller, String q, String branchId, String entryNumber, String tab, String sort, String dir, String limit) {
        boolean all = caller.isAdmin();
        String me = caller.id().toString();
        String cvScope = all ? "" : SCOPE_CV;
        String dScope = all ? "" : SCOPE_DEAL;

        List<Object> args = new ArrayList<>();
        // The select list is first in the SQL, so its parameters come first
        if (!all) {
            for (int i = 0; i < 4; i++) {
                args.add(me);
            }
        }
        StringBuilder where = baseWhere(caller, branchId, entryNumber, q, args);
        switch (tab) {
            case "openLead" -> where.append(" AND ").append(openDeal(all, ""));
            case "noOwner" -> where.append(" AND ").append(openDeal(all, " AND d.assigned_to IS NULL"));
            case "consented" -> where.append(" AND c.consent_at IS NOT NULL");
            case "notYet" -> where.append(" AND c.consent_at IS NULL");
            default -> { }
        }
        if (!all && ("openLead".equals(tab) || "noOwner".equals(tab))) {
            args.add(me);
        }

        boolean asc = !"desc".equalsIgnoreCase(dir);
        String d = asc ? "ASC" : "DESC";
        String key = sort == null ? "" : sort;
        String order = switch (key) {
            case "name" -> "lower(c.name) " + d + " NULLS LAST";
            case "lead" -> "(SELECT lower(d.product) FROM deals d WHERE d.contact_id = c.id AND d.status = 'open'" + dScope
                    + " ORDER BY d.created_at DESC, d.id LIMIT 1) " + d + " NULLS LAST";
            case "owner" -> "CASE WHEN " + openDeal(all, " AND d.assigned_to IS NULL") + " THEN '' ELSE COALESCE((SELECT lower(u.name) "
                    + "FROM deals d LEFT JOIN common.users u ON u.id = d.assigned_to WHERE d.contact_id = c.id AND d.status = 'open' "
                    + "AND d.assigned_to IS NOT NULL" + dScope + " ORDER BY d.created_at DESC, d.id LIMIT 1), '~') END " + d;
            default -> "last_message_at " + (asc ? "DESC NULLS LAST" : "ASC NULLS FIRST");
        };
        if (!all && "lead".equals(key)) {
            args.add(me);
        }
        if (!all && "owner".equals(key)) {
            args.add(me);
            args.add(me);
        }

        String sql = "SELECT c.id, c.name, c.phone, c.city, c.language, c.consent_at, "
                + "(SELECT max(cv.last_message_at) FROM conversations cv WHERE cv.contact_id = c.id" + cvScope + ") AS last_message_at, "
                + "(SELECT count(*) FROM deals d WHERE d.contact_id = c.id AND d.status = 'open'" + dScope + ") AS open_leads, "
                + "(SELECT string_agg(DISTINCT b.name, ', ') FROM conversations cv JOIN branch b ON b.id = cv.branch_id "
                + "WHERE cv.contact_id = c.id" + cvScope + ") AS branch_names, "
                + "(SELECT string_agg(DISTINCT u.name, ', ') FROM deals d JOIN common.users u ON u.id = d.assigned_to "
                + "WHERE d.contact_id = c.id AND d.status = 'open'" + dScope + ") AS owner_names "
                + "FROM contacts c" + where
                + " ORDER BY " + order + ", last_message_at DESC NULLS LAST, lower(c.name) NULLS LAST, c.phone, c.id" + limit;
        List<Map<String, Object>> rows = jdbc.query(sql, (rs, i) -> listRow(rs), args.toArray());
        addOpenLeads(rows, all ? null : me);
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
