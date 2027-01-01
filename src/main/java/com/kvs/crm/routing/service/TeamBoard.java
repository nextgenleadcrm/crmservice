package com.kvs.crm.routing.service;

import com.kvs.core.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Each rep's status, shift, load and capacity, and the tenant's managers, for the Team page */
@Service
public class TeamBoard {

    private final JdbcTemplate jdbc;
    private final NumberTeam numbers;
    private final LeadTakers takers;

    public TeamBoard(JdbcTemplate jdbc, NumberTeam numbers, LeadTakers takers) {
        this.jdbc = jdbc;
        this.numbers = numbers;
        this.takers = takers;
    }

    /**
     * Everyone a lead can be assigned to: the reps on the board, then the tenant's active managers, who have no capacity, and the
     * admins who take leads (role ADMIN, docs/plans/43-single-admin.md §7.6)
     */
    public List<Map<String, Object>> assignees(Instant now) {
        List<Map<String, Object>> list = new ArrayList<>(board(now));
        // common.users holds every tenant's users, so the tenant filter is needed here
        for (Map<String, Object> m : jdbc.queryForList(
                "SELECT u.id, u.name, u.role, (SELECT count(*) FROM deals d WHERE d.assigned_to = u.id AND d.status = 'open') AS active_leads "
                        + "FROM common.users u WHERE u.role IN ('MANAGER', 'ADMIN') AND u.active AND u.tenant_id = ? ORDER BY u.name", tenant())) {
            UUID id = (UUID) m.get("id");
            if ("ADMIN".equals(m.get("role")) && !takers.takesLeads(id)) {
                continue;
            }
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("userId", m.get("id"));
            row.put("name", m.get("name"));
            row.put("role", m.get("role"));
            row.put("status", null);
            row.put("inShift", false);
            row.put("activeLeads", ((Number) m.get("active_leads")).longValue());
            row.put("capacity", null);
            row.put("load", null);
            list.add(row);
        }
        return list;
    }

    /**
     * The tenant's active managers and admins for the Team page: name, role (MANAGER or ADMIN), branches and open leads. They
     * have no capacity or shift, since the engine gives leads only to reps. The email and phone are for the admin's editor, so
     * only an admin gets them.
     */
    public List<Map<String, Object>> managers(boolean withContact) {
        Map<UUID, List<Map<String, Object>>> branchesByUser = branchesByUser();
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> m : jdbc.queryForList(
                "SELECT u.id, u.name, u.role, u.email, u.phone_e164, "
                        + "(SELECT count(*) FROM deals d WHERE d.assigned_to = u.id AND d.status = 'open') AS active_leads "
                        + "FROM common.users u WHERE u.role IN ('MANAGER', 'ADMIN') AND u.active AND u.tenant_id = ? ORDER BY u.name", tenant())) {
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("userId", m.get("id"));
            row.put("role", m.get("role"));
            row.put("name", m.get("name"));
            row.put("activeLeads", ((Number) m.get("active_leads")).longValue());
            row.put("branches", branchesByUser.getOrDefault((UUID) m.get("id"), List.of()));
            row.put("takesLeads", "ADMIN".equals(m.get("role")) && takers.takesLeads((UUID) m.get("id")));
            if (withContact) {
                row.put("email", m.get("email"));
                row.put("phone", m.get("phone_e164"));
            }
            list.add(row);
        }
        return list;
    }

    public List<Map<String, Object>> board(Instant now) {
        var local = now.atZone(BusinessHours.ZONE);
        Set<UUID> inShift = new HashSet<>(jdbc.queryForList(
                "SELECT DISTINCT user_id FROM rep_shift WHERE day_of_week = ? AND start_time <= ? AND end_time > ?",
                UUID.class, local.getDayOfWeek().getValue(),
                java.sql.Time.valueOf(local.toLocalTime()), java.sql.Time.valueOf(local.toLocalTime())));

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT u.id, u.name, p.status, p.max_active_leads, p.max_new_per_hour, p.weight, p.last_assigned_at, "
                        + "(SELECT count(*) FROM deals d WHERE d.assigned_to = u.id AND d.status = 'open') AS active_leads, "
                        + "(SELECT count(*) FROM assignment a WHERE a.to_user_id = u.id AND a.reason <> 'STICKY' AND a.created_at > ?) AS new_last_hour, "
                        + "(SELECT min(d.created_at) FROM deals d WHERE d.assigned_to = u.id AND d.status = 'open' AND d.first_response_at IS NULL) AS oldest_unanswered "
                        + "FROM common.users u JOIN rep_profile p ON p.user_id = u.id "
                        + "WHERE u.role = 'REP' AND u.active AND u.tenant_id = ? ORDER BY u.name",
                Timestamp.from(now.minus(Duration.ofHours(1))), tenant());

        Map<UUID, List<Map<String, Object>>> branchesByUser = branchesByUser();
        Map<UUID, List<Map<String, Object>>> numbersByUser = numbers.numbersByUser();

        List<Map<String, Object>> board = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            UUID id = (UUID) r.get("id");
            double capacity = ((Number) r.get("max_active_leads")).doubleValue() * ((Number) r.get("weight")).doubleValue();
            long active = ((Number) r.get("active_leads")).longValue();
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("userId", id);
            m.put("role", "REP");
            m.put("name", r.get("name"));
            m.put("status", r.get("status"));
            m.put("inShift", inShift.contains(id));
            m.put("activeLeads", active);
            m.put("capacity", capacity);
            m.put("load", capacity <= 0 ? null : active / capacity);
            m.put("newLastHour", ((Number) r.get("new_last_hour")).longValue());
            m.put("branches", branchesByUser.getOrDefault(id, List.of()));
            m.put("numbers", numbersByUser.getOrDefault(id, List.of()));
            m.put("maxNewPerHour", r.get("max_new_per_hour"));
            m.put("oldestUnansweredSince", r.get("oldest_unanswered") == null ? null
                    : ((Timestamp) r.get("oldest_unanswered")).toInstant());
            board.add(m);
        }
        return board;
    }

    /** Which branches each person works at, for the Team page's chips and the editors */
    private Map<UUID, List<Map<String, Object>>> branchesByUser() {
        Map<UUID, List<Map<String, Object>>> byUser = new java.util.HashMap<>();
        jdbc.query("SELECT ub.user_id, b.id::text AS id, b.name FROM user_branch ub JOIN branch b ON b.id = ub.branch_id "
                + "ORDER BY b.created_at", rs -> {
            byUser.computeIfAbsent(rs.getObject("user_id", UUID.class), k -> new ArrayList<>())
                    .add(Map.of("id", rs.getString("id"), "name", rs.getString("name")));
        });
        return byUser;
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
