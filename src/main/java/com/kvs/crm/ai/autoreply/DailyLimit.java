package com.kvs.crm.ai.autoreply;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.notification.service.LiveEvent;
import com.kvs.crm.routing.service.BusinessHours;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;

/**
 * The tenant's tokens for one India day. All its AI calls count, but only automatic replies stop at the limit: a rep's draft is
 * a person's choice. The managers get one alert on the day it is reached.
 */
@Component
public class DailyLimit {

    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    public DailyLimit(JdbcTemplate jdbc, ApplicationEventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.events = events;
        this.clock = clock;
    }

    /** @param cap null for no limit */
    @Transactional
    public boolean reached(Integer cap) {
        if (cap == null) {
            return false;
        }
        Instant now = clock.instant();
        Timestamp today = Timestamp.from(now.atZone(BusinessHours.ZONE).toLocalDate().atStartOfDay(BusinessHours.ZONE).toInstant());
        Long used = jdbc.queryForObject("SELECT COALESCE(sum(input_tokens + output_tokens + cache_write_tokens + cache_read_tokens), 0) "
                + "FROM ai_usage_log WHERE created_at >= ?", Long.class, today);
        if (used == null || used < cap) {
            return false;
        }
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> null, "ai-limit:" + tenant); // two jobs, one alert
        String message = "The AI agent reached today's token limit. It sends no more automatic replies today.";
        if (jdbc.update("INSERT INTO alert (tenant_id, type, message, created_at) SELECT ?, 'AI_LIMIT', ?, ? "
                + "WHERE NOT EXISTS (SELECT 1 FROM alert WHERE type = 'AI_LIMIT' AND created_at >= ?)", tenant, message, Timestamp.from(now), today) > 0) {
            events.publishEvent(LiveEvent.toManagers(tenant, "alert.created", Map.of("type", "AI_LIMIT", "message", message)));
        }
        return true;
    }
}
