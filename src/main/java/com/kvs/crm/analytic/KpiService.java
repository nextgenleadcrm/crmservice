package com.kvs.crm.analytic;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.LeadTakers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The KPI page's numbers for a date range. Queries are the ones in docs/plans/07-testing-and-go-live.md. "Leads" are
 * deals in the LEADS pipeline. Managers only.
 */
@Service
public class KpiService {

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final LeadTakers takers;

    public KpiService(JdbcTemplate jdbc, LeadAccess access, LeadTakers takers) {
        this.jdbc = jdbc;
        this.access = access;
        this.takers = takers;
    }

    public Map<String, Object> kpis(UserRef caller, Instant from, Instant to) {
        access.requireManager(caller);
        Timestamp start = Timestamp.from(from);
        Timestamp end = Timestamp.from(to);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from);
        out.put("to", to);

        out.put("medianFirstResponseMin", jdbc.queryForObject(
                "SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM (d.first_response_at - d.created_at)) / 60) "
                        + "FROM deals d JOIN pipelines p ON p.id = d.pipeline_id AND p.code = 'LEADS' "
                        + "WHERE d.created_at BETWEEN ? AND ? AND d.first_response_at IS NOT NULL",
                Double.class, start, end));

        out.put("autoAssignPct", jdbc.queryForObject(
                "WITH first_assign AS (SELECT DISTINCT ON (deal_id) deal_id, created_by FROM assignment "
                        + "WHERE to_user_id IS NOT NULL ORDER BY deal_id, created_at) "
                        + "SELECT 100.0 * COUNT(*) FILTER (WHERE fa.created_by IS NULL) / NULLIF(COUNT(*), 0) "
                        + "FROM first_assign fa JOIN deals d ON d.id = fa.deal_id WHERE d.created_at BETWEEN ? AND ?",
                Double.class, start, end));

        out.put("sla", jdbc.queryForMap(
                "SELECT COUNT(*) FILTER (WHERE lr.reroute_count > 0) AS rerouted, "
                        + "COUNT(*) FILTER (WHERE lr.escalated) AS escalated, COUNT(*) AS total "
                        + "FROM deals d JOIN lead_routing lr ON lr.deal_id = d.id WHERE d.created_at BETWEEN ? AND ?",
                start, end));

        out.put("repliedFromPhoneApp", jdbc.queryForObject(
                "SELECT count(*) FROM messages WHERE sender_type = 'phone_app' AND created_at BETWEEN ? AND ?", Long.class, start, end));

        // The reps, and the admins who take leads: an admin is listed with the switch on, or as the solo admin (docs/plans/43, §7.9)
        out.put("load", jdbc.queryForList(
                "SELECT u.name, COUNT(d.id) AS active, (COALESCE(rp.max_active_leads, 30) * COALESCE(rp.weight, 1.00))::int AS capacity "
                        + "FROM common.users u LEFT JOIN rep_profile rp ON rp.user_id = u.id "
                        + "LEFT JOIN deals d ON d.assigned_to = u.id AND d.status = 'open' "
                        + "AND d.pipeline_id = (SELECT id FROM pipelines WHERE code = 'LEADS') "
                        + "WHERE u.active AND ((u.role = 'REP' AND rp.user_id IS NOT NULL) "
                        + "OR (u.role = 'ADMIN' AND (COALESCE(rp.admin_takes_leads, false) OR u.id = CAST(? AS uuid)))) "
                        + "GROUP BY u.name, rp.max_active_leads, rp.weight ORDER BY u.name",
                takers.soloAdmin().orElse(null)));

        out.put("missedCalls", jdbc.queryForMap(
                "WITH missed AS (SELECT c.id, EXISTS (SELECT 1 FROM task t WHERE t.deal_id = c.deal_id AND t.type = 'CALLBACK' "
                        + "AND t.created_at >= c.started_at AND t.done_at <= c.started_at + interval '15 minutes') AS called_back_15m "
                        + "FROM call_log c WHERE c.dial_status <> 'completed' AND c.started_at BETWEEN ? AND ?) "
                        + "SELECT COUNT(*) AS missed, COUNT(*) FILTER (WHERE called_back_15m) AS called_back_15m FROM missed",
                start, end));

        Map<String, Object> funnel = new LinkedHashMap<>();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT CASE d.status WHEN 'open' THEN s.code WHEN 'won' THEN 'CONVERTED' ELSE 'LOST' END AS step, COUNT(*) AS n "
                        + "FROM deals d JOIN pipeline_stages s ON s.id = d.stage_id "
                        + "JOIN pipelines p ON p.id = d.pipeline_id AND p.code = 'LEADS' "
                        + "WHERE d.created_at BETWEEN ? AND ? GROUP BY 1 ORDER BY 1",
                start, end);
        for (Map<String, Object> row : rows) {
            funnel.put((String) row.get("step"), row.get("n"));
        }
        out.put("funnel", funnel);
        return out;
    }

    /**
     * The signed-in user's own numbers for a range (the Me page): leads they were given, how fast they first replied,
     * SLA misses (leads moved away because the first reply was late), outcomes and visits. Any role may ask for their own.
     */
    public Map<String, Object> mine(UserRef caller, Instant from, Instant to) {
        Timestamp start = Timestamp.from(from);
        Timestamp end = Timestamp.from(to);
        UUID me = caller.id();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from);
        out.put("to", to);

        out.put("leadsAssigned", jdbc.queryForObject(
                "SELECT COUNT(DISTINCT deal_id) FROM assignment WHERE to_user_id = ? AND created_at >= ? AND created_at < ?",
                Long.class, me, start, end));

        // first reply measured from when the lead first reached this user
        out.put("medianFirstReplyMin", jdbc.queryForObject(
                "WITH mine AS (SELECT deal_id, MIN(created_at) AS got_at FROM assignment WHERE to_user_id = ? GROUP BY deal_id) "
                        + "SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM (d.first_response_at - m.got_at)) / 60) "
                        + "FROM deals d JOIN mine m ON m.deal_id = d.id "
                        + "WHERE d.first_response_at >= ? AND d.first_response_at < ? AND d.first_response_at >= m.got_at",
                Double.class, me, start, end));

        out.put("slaMissed", jdbc.queryForObject(
                "SELECT COUNT(*) FROM assignment WHERE from_user_id = ? AND reason = 'SLA_REROUTE' AND created_at >= ? AND created_at < ?",
                Long.class, me, start, end));

        Map<String, Object> outcomes = jdbc.queryForMap(
                "SELECT COUNT(*) FILTER (WHERE d.status = 'won') AS converted, COUNT(*) FILTER (WHERE d.status = 'lost') AS lost "
                        + "FROM deals d JOIN pipelines p ON p.id = d.pipeline_id AND p.code = 'LEADS' "
                        + "WHERE d.assigned_to = ? AND d.closed_at >= ? AND d.closed_at < ?",
                me, start, end);
        out.put("converted", outcomes.get("converted"));
        out.put("lost", outcomes.get("lost"));

        Map<String, Object> visits = jdbc.queryForMap(
                "SELECT (SELECT COUNT(*) FROM appointment WHERE booked_by = ? AND rescheduled_from IS NULL "
                        + "AND created_at >= ? AND created_at < ?) AS booked, "
                        + "(SELECT COUNT(*) FROM appointment a JOIN deals d ON d.id = a.deal_id WHERE d.assigned_to = ? "
                        + "AND a.status = 'COMPLETED' AND a.start_at >= ? AND a.start_at < ?) AS attended",
                me, start, end, me, start, end);
        out.put("visitsBooked", visits.get("booked"));
        out.put("visitsAttended", visits.get("attended"));
        return out;
    }
}
