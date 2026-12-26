package com.kvs.crm.routing.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.notification.service.LiveEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Decides who owns a lead. Each decision runs in one transaction that first takes the tenant's routing advisory lock,
 * so two decisions in one tenant never read the same loads at once.
 */
@Service
public class RoutingEngine {

    public static final Duration STICKY_WINDOW = Duration.ofDays(30);
    public static final String STICKY = "STICKY";
    public static final String QUEUED = "QUEUED";

    private final JdbcTemplate jdbc;
    private final LoadCalculator loads;
    private final NumberTeam numbers;
    private final BusinessHours hours;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;

    public RoutingEngine(JdbcTemplate jdbc, LoadCalculator loads, NumberTeam numbers, BusinessHours hours, ObjectMapper json,
                         ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.loads = loads;
        this.numbers = numbers;
        this.hours = hours;
        this.json = json;
        this.events = events;
    }

    /** reason is NEW, SLA_REROUTE or QUEUE_DRAIN, as the caller knows it. A sticky owner always records STICKY. */
    @Transactional
    public RoutingResult route(UUID dealId, Set<UUID> exclude, String reason, Instant now) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> null, "routing:" + tenant());

        Lead lead = jdbc.queryForObject(
                "SELECT d.contact_id, d.conversation_id, d.assigned_to, d.first_response_at, d.product, c.language, d.entry_number, "
                        + "d.doctor_id FROM deals d JOIN contacts c ON c.id = d.contact_id WHERE d.id = ?",
                (rs, i) -> new Lead(
                        dealId,
                        rs.getObject("contact_id", UUID.class),
                        rs.getObject("conversation_id", UUID.class),
                        rs.getObject("assigned_to", UUID.class),
                        rs.getTimestamp("first_response_at") != null,
                        rs.getString("product"),
                        rs.getString("language"),
                        rs.getString("entry_number"),
                        rs.getObject("doctor_id", UUID.class)),
                dealId);

        // The pool is the number the lead came in on: the reps who answer it, whatever the lead's branch (plan 35)
        List<RepLoad> snapshot = loads.snapshot(now, lead.entryNumber());

        Optional<UUID> previous = previousOwner(lead.contactId(), numbers.of(lead.entryNumber()), now.minus(STICKY_WINDOW));
        if (previous.isPresent() && !exclude.contains(previous.get())) {
            Optional<RepLoad> sticky = snapshot.stream()
                    .filter(r -> r.userId().equals(previous.get()) && r.inShift())
                    .findFirst();
            if (sticky.isPresent()) {
                return assign(lead, sticky.get(), STICKY, snapshot, now);
            }
        }

        // A lead with a doctor goes first to that doctor's reps (rep_doctor); if none of them can take it, anyone may
        Optional<RepLoad> chosen = Optional.empty();
        if (lead.doctorId() != null) {
            Set<UUID> linked = new HashSet<>(jdbc.queryForList(
                    "SELECT user_id FROM rep_doctor WHERE doctor_id = ?", UUID.class, lead.doctorId()));
            List<RepLoad> linkedReps = snapshot.stream().filter(r -> linked.contains(r.userId())).toList();
            chosen = RoutingPolicy.choose(linkedReps, exclude, lead.language(), lead.product());
        }
        if (chosen.isEmpty()) {
            chosen = RoutingPolicy.choose(snapshot, exclude, lead.language(), lead.product());
        }
        return chosen.map(rep -> assign(lead, rep, reason, snapshot, now))
                .orElseGet(() -> queue(lead, snapshot, now));
    }

    /**
     * Starts the first-reply deadline of a lead again when somebody gets it outside the engine (a manager's assignment, an answered
     * call). The old one may have passed in the queue, and the next tick would take the lead away again. A lead without a deadline
     * (never routed, escalated, or answered) gets none here, so the tick leaves it with the person a manager chose.
     */
    public void restartSla(UUID dealId, Instant now) {
        jdbc.update("UPDATE lead_routing SET sla_due_at = ? WHERE deal_id = ? AND sla_due_at IS NOT NULL "
                        + "AND EXISTS (SELECT 1 FROM deals d WHERE d.id = lead_routing.deal_id AND d.first_response_at IS NULL)",
                Timestamp.from(hours.slaDeadline(now)), dealId);
    }

    /** Stops the first-reply clock, once a rep has answered */
    public void stopSla(UUID dealId) {
        jdbc.update("UPDATE lead_routing SET sla_due_at = NULL WHERE deal_id = ?", dealId);
    }

    /** The sticky owner: of the people who answer this number, the one who last had a lead of this contact. */
    private Optional<UUID> previousOwner(UUID contactId, NumberTeam.Team team, Instant since) {
        return jdbc.queryForList(
                "SELECT a.to_user_id FROM assignment a JOIN deals d ON d.id = a.deal_id "
                        + "WHERE d.contact_id = ? AND a.to_user_id IS NOT NULL AND a.created_at > ? "
                        + "ORDER BY a.created_at DESC",
                UUID.class, contactId, Timestamp.from(since)).stream().filter(team::has).findFirst();
    }

    private RoutingResult assign(Lead lead, RepLoad rep, String reason, List<RepLoad> snapshot, Instant now) {
        String tenant = tenant();
        jdbc.update("UPDATE deals SET assigned_to = ?, version = version + 1, updated_at = ? WHERE id = ?",
                rep.userId(), Timestamp.from(now), lead.dealId());
        if (lead.conversationId() != null) {
            jdbc.update("UPDATE conversations SET assigned_agent_id = ?, updated_at = ? WHERE id = ?",
                    rep.userId(), Timestamp.from(now), lead.conversationId());
        }
        jdbc.update("INSERT INTO lead_routing (deal_id, tenant_id, assigned_at, queued_at) VALUES (?, ?, ?, NULL) "
                        + "ON CONFLICT (deal_id) DO UPDATE SET assigned_at = EXCLUDED.assigned_at, queued_at = NULL",
                lead.dealId(), tenant, Timestamp.from(now));
        if (!lead.answered()) {
            jdbc.update("UPDATE lead_routing SET sla_due_at = ? WHERE deal_id = ?",
                    Timestamp.from(hours.slaDeadline(now)), lead.dealId());
        }
        jdbc.update("UPDATE rep_profile SET last_assigned_at = ? WHERE user_id = ?", Timestamp.from(now), rep.userId());
        insertAssignment(tenant, lead, lead.assignedTo(), rep.userId(), reason, snapshot, now);
        events.publishEvent(LiveEvent.toRep(tenant, rep.userId(), "lead.assigned",
                Map.of("dealId", lead.dealId(), "reason", reason)));
        return new RoutingResult(rep.userId(), reason);
    }

    private RoutingResult queue(Lead lead, List<RepLoad> snapshot, Instant now) {
        String tenant = tenant();
        if (lead.assignedTo() != null) {
            jdbc.update("UPDATE deals SET assigned_to = NULL, version = version + 1, updated_at = ? WHERE id = ?",
                    Timestamp.from(now), lead.dealId());
            if (lead.conversationId() != null) {
                jdbc.update("UPDATE conversations SET assigned_agent_id = NULL, updated_at = ? WHERE id = ?",
                        Timestamp.from(now), lead.conversationId());
            }
        }
        jdbc.update("INSERT INTO lead_routing (deal_id, tenant_id, queued_at) VALUES (?, ?, ?) "
                        + "ON CONFLICT (deal_id) DO UPDATE SET queued_at = EXCLUDED.queued_at",
                lead.dealId(), tenant, Timestamp.from(now));
        if (!lead.answered()) {
            jdbc.update("UPDATE lead_routing SET sla_due_at = ? WHERE deal_id = ?",
                    Timestamp.from(hours.slaDeadline(now)), lead.dealId());
        }
        insertAssignment(tenant, lead, lead.assignedTo(), null, QUEUED, snapshot, now);
        return new RoutingResult(null, QUEUED);
    }

    private void insertAssignment(String tenant, Lead lead, UUID from, UUID to, String reason,
                                  List<RepLoad> snapshot, Instant now) {
        jdbc.update("INSERT INTO assignment (tenant_id, deal_id, from_user_id, to_user_id, reason, load_snapshot, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)",
                tenant, lead.dealId(), from, to, reason, snapshotJson(snapshot), Timestamp.from(now));
    }

    private String snapshotJson(List<RepLoad> snapshot) {
        List<Map<String, Object>> rows = snapshot.stream().map(r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("user", r.userId());
            m.put("active", r.activeLeads());
            m.put("capacity", r.capacity());
            m.put("newLastHour", r.newLastHour());
            m.put("load", r.loadScore());
            m.put("inShift", r.inShift());
            return m;
        }).toList();
        try {
            return json.writeValueAsString(rows);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not write the load snapshot", e);
        }
    }

    private record Lead(UUID dealId, UUID contactId, UUID conversationId, UUID assignedTo, boolean answered,
                        String product, String language, String entryNumber, UUID doctorId) {
    }
    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
