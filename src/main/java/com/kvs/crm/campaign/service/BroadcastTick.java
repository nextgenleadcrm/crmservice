package com.kvs.crm.campaign.service;

import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.web.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * The broadcast tick for one tenant (run every minute by BroadcastScheduler, inside the tenant's context; tests call it
 * directly). It starts due scheduled broadcasts while business hours are open (this includes one the send job put back
 * to wait when the hours ended mid-send: it carries on with the rows it had not reached), fails rows whose send was never
 * confirmed, drops statuses that waited for a message id nobody claimed, and marks sending broadcasts sent when no row is
 * left.
 */
@Slf4j
@Service
public class BroadcastTick {

    private final JdbcTemplate jdbc;
    private final BroadcastService broadcasts;
    private final BusinessHours hours;
    private final BroadcastStatusListener statuses;
    private final BroadcastUploadService uploads;

    public BroadcastTick(JdbcTemplate jdbc, BroadcastService broadcasts, BusinessHours hours, BroadcastStatusListener statuses,
                         BroadcastUploadService uploads) {
        this.jdbc = jdbc;
        this.broadcasts = broadcasts;
        this.hours = hours;
        this.statuses = statuses;
        this.uploads = uploads;
    }

    public void tick(Instant now) {
        statuses.purgeWaiting(now);
        int purged = uploads.purgeUnattached(now);
        if (purged > 0) {
            log.info("{} uploaded list(s) that no draft took were removed after 24 hours", purged);
        }
        int unconfirmed = broadcasts.failUnconfirmed(now);
        if (unconfirmed > 0) {
            log.warn("{} broadcast message(s) were never confirmed and are failed, not sent again", unconfirmed);
        }
        for (UUID id : jdbc.queryForList("SELECT id FROM broadcast WHERE status = 'sending'", UUID.class)) {
            broadcasts.finishIfDone(id, now);
        }
        if (!hours.isOpen(now)) {
            return;
        }
        for (UUID id : jdbc.queryForList("SELECT id FROM broadcast WHERE status = 'scheduled' AND scheduled_at <= ? "
                + "ORDER BY scheduled_at", UUID.class, Timestamp.from(now))) {
            try {
                broadcasts.startScheduled(id, now);
            } catch (ApiException e) {
                if ("another_sending".equals(e.code())) {
                    continue; // tried again next minute, after the other one finishes
                }
                broadcasts.failScheduled(id, e.getMessage(), now);
                log.warn("Scheduled broadcast {} could not start: {}", id, e.code());
            }
        }
    }

    /** True when this tenant has a broadcast the tick has work for; lets the scheduler skip quiet tenants cheaply */
    public boolean hasWork() {
        // Waiting statuses count too: the tick drops them after an hour, also once the last broadcast has finished
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM broadcast WHERE status IN ('scheduled', 'sending')) "
                + "OR EXISTS (SELECT 1 FROM broadcast_status_wait) "
                + "OR EXISTS (SELECT 1 FROM broadcast_upload WHERE broadcast_id IS NULL)", Boolean.class));
    }
}
