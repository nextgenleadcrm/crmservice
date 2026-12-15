package com.kvs.crm.channel.service;

import com.kvs.crm.notification.service.LiveEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Raises an INTEGRATION_ERROR alert for the tenant's managers, once per message while it is unacknowledged. Runs inside the
 * tenant's context. Used by the Embedded Signup token check (docs/plans/23-whatsapp-embedded-signup.md, §7).
 */
@Component
public class IntegrationAlerts {

    static final String TYPE = "INTEGRATION_ERROR";

    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher events;

    public IntegrationAlerts(JdbcTemplate jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    /** Returns true when a new alert was raised (false when the same message is already open). */
    public boolean raise(String tenantId, String message) {
        int inserted = jdbc.update(
                "INSERT INTO alert (tenant_id, type, message, created_at) "
                        + "SELECT ?, ?, ?, now() "
                        + "WHERE NOT EXISTS (SELECT 1 FROM alert WHERE message = ? AND acked_at IS NULL)",
                tenantId, TYPE, message, message);
        if (inserted > 0) {
            events.publishEvent(LiveEvent.toManagers(tenantId, "alert.created", Map.of("type", TYPE, "message", message)));
        }
        return inserted > 0;
    }
}
