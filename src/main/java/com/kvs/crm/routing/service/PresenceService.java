package com.kvs.crm.routing.service;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.UUID;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/** A rep's own status and heartbeat. Going ONLINE drains the queue at once. */
@Service
public class PresenceService {

    static final Set<String> STATUSES = Set.of("ONLINE", "BREAK", "OFFLINE");

    private final JdbcTemplate jdbc;
    private final QueueDrain drain;
    private final RepAvailability availability;
    private final LeadTakers takers;

    public PresenceService(JdbcTemplate jdbc, QueueDrain drain, RepAvailability availability, LeadTakers takers) {
        this.jdbc = jdbc;
        this.drain = drain;
        this.availability = availability;
        this.takers = takers;
    }

    /**
     * An admin turns "I also take leads" on or off (docs/plans/43-single-admin.md, §6). Turning it on gives the queued leads out
     * at once, as a rep going online does.
     */
    public void setLeadSwitch(UserRef caller, boolean on, Instant now) {
        takers.setSwitch(caller, on);
        if (on) {
            drain.drain(now);
        }
    }

    /**
     * LEAVE is set by a manager, not by the rep, so it is refused here. BREAK and OFFLINE also end "keep getting leads when the
     * app is closed" (RepAvailability).
     */
    public void setStatus(UUID userId, String status, Instant now) {
        if (!STATUSES.contains(status)) {
            throw new IllegalArgumentException("status must be ONLINE, BREAK or OFFLINE");
        }
        int updated = jdbc.update(
                "UPDATE rep_profile SET status = ?, status_changed_at = ?, last_seen_at = ?, "
                        + "available_until = CASE WHEN CAST(? AS boolean) THEN available_until END "
                        + "WHERE user_id = ? AND status <> 'LEAVE'",
                status, Timestamp.from(now), Timestamp.from(now), "ONLINE".equals(status), userId);
        if (updated == 0) {
            throw new IllegalStateException("No rep profile to update, or the rep is on leave");
        }
        if ("ONLINE".equals(status)) {
            drain.drain(now);
        }
    }

    /**
     * The browser's heartbeat. It counts only when the rep was active in the browser (active = true): then the rep
     * is ONLINE, so an OFFLINE rep comes back online by using the app and the queue drains. Without activity the
     * heartbeat changes nothing, and RoutingTick sets the rep OFFLINE after PRESENCE_TIMEOUT. BREAK and LEAVE stay as set.
     */
    public void heartbeat(UUID userId, boolean active, Instant now) {
        if (!active) {
            return;
        }
        int wentOnline = jdbc.update(
                "UPDATE rep_profile SET status = 'ONLINE', status_changed_at = ?, last_seen_at = ? "
                        + "WHERE user_id = ? AND status = 'OFFLINE'",
                Timestamp.from(now), Timestamp.from(now), userId);
        if (wentOnline > 0) {
            drain.drain(now);
            return;
        }
        jdbc.update("UPDATE rep_profile SET last_seen_at = ? WHERE user_id = ?", Timestamp.from(now), userId);
    }

    /**
     * The rep's own status, shift, load and capacity. A user with no rep profile gets empty fields. An admin gets the status only
     * while "I also take leads" is on. takesLeads, solo and limited say what the app shows (docs/plans/43-single-admin.md §7.3).
     */
    public java.util.Map<String, Object> me(UUID userId, Instant now) {
        boolean admin = "ADMIN".equals(takers.roleOf(userId));
        boolean switchOn = takers.switchedOn().contains(userId);
        boolean takes = admin && takers.takesLeads(userId);
        boolean solo = takers.soloAdmin().filter(userId::equals).isPresent();
        java.util.List<java.util.Map<String, Object>> rows = jdbc.queryForList(
                "SELECT p.status, p.max_active_leads, p.max_new_per_hour, p.weight, p.available_until, "
                        + "(SELECT count(*) FROM deals d WHERE d.assigned_to = p.user_id AND d.status = 'open') AS active_leads, "
                        + "(SELECT count(*) FROM assignment a WHERE a.to_user_id = p.user_id AND a.reason <> 'STICKY' AND a.created_at > ?) AS new_last_hour "
                        + "FROM rep_profile p WHERE p.user_id = ?",
                Timestamp.from(now.minus(Duration.ofHours(1))), userId);
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("takesLeads", takes);
        out.put("switchOn", switchOn);
        out.put("solo", solo);
        out.put("limited", !takes);
        if (rows.isEmpty() || (admin && !switchOn)) {
            out.put("status", null);
            out.put("availableUntil", null);
            Instant shiftEnd = takes ? availability.shiftEnd(userId, now) : null;
            out.put("shiftEndsAt", shiftEnd == null ? null : shiftEnd.toString());
            return out;
        }
        java.util.Map<String, Object> r = rows.get(0);
        double capacity = ((Number) r.get("max_active_leads")).doubleValue() * ((Number) r.get("weight")).doubleValue();
        long active = ((Number) r.get("active_leads")).longValue();
        out.put("status", r.get("status"));
        out.put("activeLeads", active);
        out.put("capacity", capacity);
        out.put("load", capacity <= 0 ? null : active / capacity);
        out.put("newLastHour", ((Number) r.get("new_last_hour")).longValue());
        out.put("maxNewPerHour", r.get("max_new_per_hour"));
        Timestamp until = (Timestamp) r.get("available_until");
        // A time that has just passed is cleared by the next tick; the app must not show it until then
        out.put("availableUntil", until == null || !until.toInstant().isAfter(now) ? null : until.toInstant().toString());
        Instant shiftEnd = availability.shiftEnd(userId, now);
        out.put("shiftEndsAt", shiftEnd == null ? null : shiftEnd.toString());
        return out;
    }
}
