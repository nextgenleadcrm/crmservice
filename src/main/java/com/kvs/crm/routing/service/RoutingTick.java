package com.kvs.crm.routing.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.notification.service.LiveEvent;
import org.springframework.context.ApplicationEventPublisher;

import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * One pass of the routing tick for one tenant: re-route leads past their first-reply deadline, escalate the ones that keep
 * slipping, alert on long queue waits, drain the queue, and take reps who went silent offline.
 */
@Service
public class RoutingTick {

    public static final int MAX_REROUTES = 2;
    public static final Duration QUEUE_ALERT_AFTER = Duration.ofMinutes(10);
    public static final Duration PRESENCE_TIMEOUT = Duration.ofMinutes(10);

    /** ownerWasLate: the owner had the lead before its deadline passed, so it is theirs that was missed */
    private record Breach(UUID dealId, int rerouteCount, UUID owner, boolean ownerWasLate) {
    }

    private final JdbcTemplate jdbc;
    private final RoutingEngine routing;
    private final QueueDrain drain;
    private final RepAvailability availability;
    private final LeadTakers takers;

    private final ApplicationEventPublisher events;

    public RoutingTick(JdbcTemplate jdbc, RoutingEngine routing, QueueDrain drain, RepAvailability availability, LeadTakers takers,
                       ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.routing = routing;
        this.drain = drain;
        this.availability = availability;
        this.takers = takers;
        this.events = events;
    }

    /** Runs in the current tenant's context */
    public void tickTenant(Instant now) {
        warnBeforeBreach(now);
        reroute(now);
        alertLongQueueWaits(now);
        drain.drain(now);
        sweepSilentReps(now);
    }

    /** Tells the owner, one minute ahead, that a lead's first-reply deadline is close */
    private void warnBeforeBreach(Instant now) {
        String tenant = tenantId();
        List<UUID[]> soon = jdbc.query(
                "SELECT r.deal_id, d.assigned_to FROM lead_routing r JOIN deals d ON d.id = r.deal_id "
                        + "WHERE r.sla_due_at > ? AND r.sla_due_at <= ? AND r.escalated = false "
                        + "AND d.status = 'open' AND d.assigned_to IS NOT NULL",
                (rs, i) -> new UUID[]{rs.getObject("deal_id", UUID.class), rs.getObject("assigned_to", UUID.class)},
                Timestamp.from(now), Timestamp.from(now.plus(Duration.ofMinutes(1))));
        for (UUID[] lead : soon) {
            events.publishEvent(LiveEvent.toRep(tenant, lead[1], "lead.sla_warning", Map.of("dealId", lead[0])));
        }
    }

    private void reroute(Instant now) {
        Optional<UUID> solo = takers.soloAdmin();
        List<Breach> breaches = jdbc.query(
                "SELECT r.deal_id, r.reroute_count, d.assigned_to, r.assigned_at <= r.sla_due_at AS owner_was_late FROM lead_routing r JOIN deals d ON d.id = r.deal_id "
                        + "WHERE r.sla_due_at IS NOT NULL AND r.sla_due_at <= ? AND r.escalated = false "
                        + "AND d.status = 'open' AND d.assigned_to IS NOT NULL",
                (rs, i) -> new Breach(rs.getObject("deal_id", UUID.class), rs.getInt("reroute_count"),
                        rs.getObject("assigned_to", UUID.class), rs.getBoolean("owner_was_late")),
                Timestamp.from(now));
        // First everyone who loses a lead, then the leads: a rep whose phone is out of reach must not get another one's lead
        breaches.stream().filter(b -> b.rerouteCount() < MAX_REROUTES && b.ownerWasLate()).map(Breach::owner)
                .filter(owner -> solo.isEmpty() || !owner.equals(solo.get())).distinct()
                .forEach(owner -> availability.missedLead(owner, now));
        for (Breach b : breaches) {
            // The solo admin has nobody to pass the lead to. Their clock ends and the lead is marked late, with no alert (decision 4)
            if (solo.isPresent() && solo.get().equals(b.owner())) {
                jdbc.update("UPDATE lead_routing SET escalated = true, sla_due_at = NULL WHERE deal_id = ?", b.dealId());
                continue;
            }
            if (b.rerouteCount() >= MAX_REROUTES) {
                escalate(b.dealId(), now);
                continue;
            }
            jdbc.update("UPDATE lead_routing SET reroute_count = reroute_count + 1 WHERE deal_id = ?", b.dealId());
            Set<UUID> exclude = new HashSet<>(pastOwners(b.dealId()));
            exclude.add(b.owner());
            routing.route(b.dealId(), exclude, "SLA_REROUTE", now);
        }
    }

    /** Flags the lead, alerts a manager, and stops automatic re-routing. The owner stays. */
    private void escalate(UUID dealId, Instant now) {
        jdbc.update("UPDATE lead_routing SET escalated = true, sla_due_at = NULL WHERE deal_id = ?", dealId);
        alert("ESCALATION", dealId, "Lead not answered after " + MAX_REROUTES + " re-routes. A manager needs to act.", now);
    }

    private void alertLongQueueWaits(Instant now) {
        List<UUID> due = jdbc.queryForList(
                "SELECT deal_id FROM lead_routing WHERE queued_at IS NOT NULL AND queued_at <= ? AND queued_alert_sent = false",
                UUID.class, Timestamp.from(now.minus(QUEUE_ALERT_AFTER)));
        for (UUID dealId : due) {
            alert("QUEUE_WAIT", dealId, "Lead has waited in the queue for more than 10 minutes.", now);
            jdbc.update("UPDATE lead_routing SET queued_alert_sent = true WHERE deal_id = ?", dealId);
        }
    }

    /** Reps who are ONLINE but have sent no heartbeat for PRESENCE_TIMEOUT go OFFLINE, unless the mobile app keeps them available */
    private void sweepSilentReps(Instant now) {
        availability.endPassed(now);
        jdbc.update("UPDATE rep_profile SET status = 'OFFLINE', status_changed_at = ? "
                        + "WHERE status = 'ONLINE' AND available_until IS NULL AND COALESCE(last_seen_at, status_changed_at) < ?",
                Timestamp.from(now), Timestamp.from(now.minus(PRESENCE_TIMEOUT)));
    }

    private List<UUID> pastOwners(UUID dealId) {
        return jdbc.queryForList("SELECT DISTINCT to_user_id FROM assignment WHERE deal_id = ? AND to_user_id IS NOT NULL",
                UUID.class, dealId);
    }

    private void alert(String type, UUID dealId, String message, Instant now) {
        String tenant = tenantId();
        jdbc.update("INSERT INTO alert (tenant_id, type, deal_id, message, created_at) VALUES (?, ?, ?, ?, ?)",
                tenant, type, dealId, message, Timestamp.from(now));
        events.publishEvent(LiveEvent.toManagers(tenant, "alert.created", Map.of("type", type, "dealId", dealId, "message", message)));
    }

    private static String tenantId() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
