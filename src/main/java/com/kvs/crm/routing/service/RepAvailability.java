package com.kvs.crm.routing.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.mobile.MobileSessions;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.notification.push.PushProperties;
import com.kvs.crm.notification.service.LiveEvent;
import com.kvs.crm.web.ApiException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * "Keep getting leads when the app is closed" (docs/plans/32-mobile-app.md, §5.2): until rep_profile.available_until the rep stays
 * ONLINE without a heartbeat, because a push alert reaches the phone. It ends by itself: at the end of the shift (RoutingTick), on
 * a break or OFFLINE (PresenceService), when the rep's last phone goes away (MobileSessions), and here after one missed lead.
 */
@Service
public class RepAvailability {

    private final JdbcTemplate jdbc;
    private final MobileSessions sessions;
    private final PushProperties push;
    private final QueueDrain drain;
    private final ApplicationEventPublisher events;
    private final LeadTakers takers;
    private final BusinessHours hours;

    public RepAvailability(JdbcTemplate jdbc, MobileSessions sessions, PushProperties push, QueueDrain drain, ApplicationEventPublisher events,
                           LeadTakers takers, BusinessHours hours) {
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.push = push;
        this.drain = drain;
        this.events = events;
        this.takers = takers;
        this.hours = hours;
    }

    /**
     * The end of the rep's shift today (IST), or null when there is none or it is over. With two shifts in a day, the later end.
     * An admin who takes leads works the business hours, so their end is the close of today.
     */
    public Instant shiftEnd(UUID userId, Instant now) {
        if (takers.takesLeads(userId)) {
            return hours.closeToday(now);
        }
        LocalDateTime local = now.atZone(BusinessHours.ZONE).toLocalDateTime();
        LocalDate today = local.toLocalDate();
        LocalTime end = jdbc.queryForObject("SELECT max(end_time) FROM rep_shift WHERE user_id = ? AND day_of_week = ? AND end_time > ?",
                LocalTime.class, userId, today.getDayOfWeek().getValue(), local.toLocalTime());
        return end == null ? null : today.atTime(end).atZone(BusinessHours.ZONE).toInstant();
    }

    /** Turns it on until the end of today's shift, and the rep ONLINE. The phone must have a push token: an alert is all it gets. */
    public Instant turnOn(UserRef caller, UUID mobileSession, Instant now) {
        boolean adminTakes = "ADMIN".equals(caller.role()) && takers.takesLeads(caller.id());
        if (adminTakes) {
            // A solo admin may have no rep_profile row yet: the row is what the status and the availability are kept in
            jdbc.update("INSERT INTO rep_profile (user_id, tenant_id, status) VALUES (?, ?, 'OFFLINE') ON CONFLICT (user_id) DO NOTHING",
                    caller.id(), TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context")));
        }
        List<String> status = "REP".equals(caller.role()) || adminTakes
                ? jdbc.queryForList("SELECT status FROM rep_profile WHERE user_id = ?", String.class, caller.id()) : List.of();
        if (status.isEmpty()) {
            throw ApiException.conflict("no_rep_profile", "Only a rep gets leads");
        }
        if ("LEAVE".equals(status.get(0))) {
            throw ApiException.conflict("on_leave", "You are on leave");
        }
        Instant until = shiftEnd(caller.id(), now);
        if (until == null) {
            throw ApiException.conflict("no_shift_today", "You have no shift today, or it is over");
        }
        // With push off on the server no phone is ever alerted, so a closed app would only miss leads
        if (!push.on() || !sessions.hasPhone(mobileSession)) {
            throw ApiException.conflict("no_push", "This phone does not get alerts yet. Allow notifications first.");
        }
        Timestamp at = Timestamp.from(now);
        jdbc.update("UPDATE rep_profile SET status_changed_at = CASE WHEN status = 'ONLINE' THEN status_changed_at ELSE ? END, "
                + "status = 'ONLINE', last_seen_at = ?, available_until = ? WHERE user_id = ? AND status <> 'LEAVE'",
                at, at, Timestamp.from(until), caller.id());
        drain.drain(now);
        return until;
    }

    /** Turns it off. The status stays, and the 10 minutes without a heartbeat start now. */
    public void turnOff(UUID userId, Instant now) {
        jdbc.update("UPDATE rep_profile SET available_until = NULL, last_seen_at = ? WHERE user_id = ? AND available_until IS NOT NULL",
                Timestamp.from(now), userId);
    }

    /**
     * The rep missed a lead's first reply. If they were only kept available, the phone may be out of reach: they go OFFLINE and are
     * told, so one unreachable phone costs one lead and not a shift of them. Any other rep keeps their status.
     */
    @Transactional
    public void missedLead(UUID userId, Instant now) {
        int stopped = jdbc.update("UPDATE rep_profile SET status = 'OFFLINE', status_changed_at = ?, available_until = NULL "
                + "WHERE user_id = ? AND status = 'ONLINE' AND available_until > ?", Timestamp.from(now), userId, Timestamp.from(now));
        if (stopped > 0) {
            String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
            events.publishEvent(LiveEvent.toRep(tenant, userId, "availability.off", Map.of()));
        }
    }

    /** The shift is over: the usual 10-minute rule applies again */
    public void endPassed(Instant now) {
        jdbc.update("UPDATE rep_profile SET available_until = NULL WHERE available_until <= ?", Timestamp.from(now));
    }
}
