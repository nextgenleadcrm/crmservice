package com.kvs.crm.routing.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.notification.service.LiveEvent;
import org.springframework.context.ApplicationEventPublisher;

import java.util.Map;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * A manager gives an open lead to a rep, or a rep hands over an open lead of their own. The reason is optional and, when given,
 * kept in the assignment history, with the caller as the one who made the change. This bypasses the engine, as 04-routing-engine.md describes.
 */
@Service
public class ManualAssignService {

    private record Current(String status, UUID owner) {
    }

    private final JdbcTemplate jdbc;
    private final RoutingEngine routing;
    private final ApplicationEventPublisher events;
    private final LeadTakers takers;

    public ManualAssignService(JdbcTemplate jdbc, RoutingEngine routing, LeadTakers takers, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.routing = routing;
        this.takers = takers;
        this.events = events;
    }

    @Transactional
    public void reassign(UserRef caller, UUID dealId, UUID toUser, String note, Instant now) {
        String reason = note == null || note.isBlank() ? null : note.trim();
        // Locked, so a rep can't hand over a lead that is being given to somebody else at the same moment
        Current lead = jdbc.query("SELECT status, assigned_to FROM deals WHERE id = ? FOR UPDATE",
                rs -> rs.next() ? new Current(rs.getString(1), rs.getObject(2, UUID.class)) : null, dealId);
        // Another rep's lead is answered as not found, as in LeadAccess
        if (lead == null || (!caller.isManager() && !caller.id().equals(lead.owner()))) {
            throw ApiException.notFound();
        }
        if (!"open".equals(lead.status())) {
            throw ApiException.conflict("lead_closed", "Only open leads can be assigned");
        }
        // It would only start the rep's own reply clock again
        if (!caller.isManager() && caller.id().equals(toUser)) {
            throw ApiException.badRequest("already_owner", "The lead is already yours");
        }
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        // common.users holds every tenant's users: a lead may go only to this tenant's rep or manager
        Boolean isAssignable = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM common.users WHERE id = ? AND tenant_id = ? AND role IN ('REP', 'MANAGER') AND active)",
                Boolean.class, toUser, tenant);
        // An admin is given leads only while they take them (docs/plans/43-single-admin.md, §7.6)
        if (!Boolean.TRUE.equals(isAssignable) && !takers.takesLeads(toUser)) {
            throw ApiException.badRequest("not_a_rep", "The target is not an active rep or manager");
        }

        Timestamp at = Timestamp.from(now);
        UUID from = lead.owner();
        jdbc.update("UPDATE deals SET assigned_to = ?, version = version + 1, updated_at = ? WHERE id = ?", toUser, at, dealId);
        jdbc.update("UPDATE conversations SET assigned_agent_id = ?, updated_at = ? "
                + "WHERE id = (SELECT conversation_id FROM deals WHERE id = ?)", toUser, at, dealId);
        jdbc.update("INSERT INTO lead_routing (deal_id, tenant_id, assigned_at, queued_at) VALUES (?, ?, ?, NULL) "
                + "ON CONFLICT (deal_id) DO UPDATE SET assigned_at = EXCLUDED.assigned_at, queued_at = NULL", dealId, tenant, at);
        routing.restartSla(dealId, now);
        jdbc.update("INSERT INTO assignment (tenant_id, deal_id, from_user_id, to_user_id, reason, note, created_by, created_at) "
                + "VALUES (?, ?, ?, ?, 'MANUAL', ?, ?, ?)", tenant, dealId, from, toUser, reason, caller.id(), at);
        Map<String, Object> data = Map.of("dealId", dealId, "reason", reason != null ? reason : caller.isManager() ? "Assigned by a manager" : "Handed over by another rep",
                "by", caller.id());
        events.publishEvent(LiveEvent.toOwnerAndManagers(tenant, toUser, "lead.reassigned", data));
        if (from != null && !from.equals(toUser)) {
            events.publishEvent(LiveEvent.toRep(tenant, from, "lead.reassigned", data));
        }
    }
}
