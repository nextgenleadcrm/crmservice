package com.kvs.crm.ai.autoreply;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.notification.service.LiveEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;

/** Tells the people that a customer may be in danger. Call it in the transaction that decided so. */
@Component
public class EmergencyAlert {

    /** The handoff reason of an emergency */
    public static final String REASON = "emergency";

    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    public EmergencyAlert(JdbcTemplate jdbc, ApplicationEventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.events = events;
        this.clock = clock;
    }

    /** @param owner null when nobody owns the lead */
    public void raise(UUID dealId, UUID owner) {
        toFront(dealId);
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        String message = "Possible emergency: a customer needs a person now.";
        jdbc.update("INSERT INTO alert (tenant_id, type, deal_id, message, created_at) VALUES (?, 'AI_EMERGENCY', ?, ?, ?)",
                tenant, dealId, message, Timestamp.from(clock.instant()));
        events.publishEvent(LiveEvent.toOwnerAndManagers(tenant, owner, "alert.created",
                Map.of("type", "AI_EMERGENCY", "dealId", dealId, "message", message)));
    }

    /** The queue drains the oldest first. The alert replaces the one for a long wait. Nothing happens to a lead that isn't queued. */
    public void toFront(UUID dealId) {
        jdbc.update("UPDATE lead_routing SET queued_at = LEAST(queued_at, (SELECT min(q.queued_at) FROM lead_routing q) - interval '1 second'), "
                + "queued_alert_sent = true WHERE deal_id = ? AND queued_at IS NOT NULL", dealId);
    }
}
