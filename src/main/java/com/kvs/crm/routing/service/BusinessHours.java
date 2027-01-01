package com.kvs.crm.routing.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The tenant's opening hours in IST, from its table business_hours (docs/plans/18-second-tenant.md, S4): a weekday with an
 * open time and a close time, or closed. Each rep's own shift comes from rep_shift; see LoadCalculator.
 *
 * <p>It reads the hours of the tenant in context, so call it where a tenant is set (a request, or inside TenantJobs). The
 * table starts as Monday to Saturday 10:00-19:00, which is what every tenant had before it was a table. A table with no open
 * day is read as those default hours and logged, so a mistake in the data can't stop routing.</p>
 */
@Slf4j
@Component
public class BusinessHours {

    public static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    static final Duration FIRST_REPLY_SLA = Duration.ofMinutes(5);

    private final JdbcTemplate jdbc;

    public BusinessHours(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The tenant's hours for each day it is open. Never empty: see the class comment. */
    public Week week() {
        Map<DayOfWeek, Span> open = new EnumMap<>(DayOfWeek.class);
        jdbc.query("SELECT day_of_week, open_time, close_time FROM business_hours WHERE open_time IS NOT NULL", rs -> {
            open.put(DayOfWeek.of(rs.getInt("day_of_week")),
                    new Span(rs.getObject("open_time", LocalTime.class), rs.getObject("close_time", LocalTime.class)));
        });
        if (open.isEmpty()) {
            log.warn("The tenant has no open day in business_hours: using the default hours (Mon-Sat 10:00-19:00)");
            return Week.defaults();
        }
        return new Week(open);
    }

    public boolean isOpen(Instant now) {
        return week().isOpen(now);
    }

    /** The next moment the business opens after now */
    public Instant nextOpening(Instant now) {
        return week().nextOpening(now);
    }

    /** First-reply deadline: 5 minutes from now in business hours, otherwise 5 minutes after the next opening */
    public Instant slaDeadline(Instant now) {
        return week().slaDeadline(now);
    }

    /** The close of today's hours, while they have not yet ended; null on a closed day. An admin's shift (docs/plans/43, §7.8). */
    public Instant closeToday(Instant now) {
        return week().closeToday(now);
    }

    /** One open day: local IST times, close after open */
    public record Span(LocalTime open, LocalTime close) {
    }

    /** The days the business is open, each with its hours. A day that is not in the map is closed. No database: plain logic. */
    public record Week(Map<DayOfWeek, Span> open) {

        private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH);

        /** Monday to Saturday 10:00-19:00: what every tenant had before the hours were a table */
        public static Week defaults() {
            Map<DayOfWeek, Span> days = new EnumMap<>(DayOfWeek.class);
            for (DayOfWeek d : DayOfWeek.values()) {
                if (d != DayOfWeek.SUNDAY) {
                    days.put(d, new Span(LocalTime.of(10, 0), LocalTime.of(19, 0)));
                }
            }
            return new Week(days);
        }

        public boolean isOpen(Instant now) {
            ZonedDateTime local = now.atZone(ZONE);
            Span span = open.get(local.getDayOfWeek());
            if (span == null) {
                return false;
            }
            LocalTime t = local.toLocalTime();
            return !t.isBefore(span.open()) && t.isBefore(span.close());
        }

        public Instant nextOpening(Instant now) {
            LocalDate day = now.atZone(ZONE).toLocalDate();
            for (int i = 0; i <= 8; i++) {
                LocalDate d = day.plusDays(i);
                Span span = open.get(d.getDayOfWeek());
                if (span != null) {
                    Instant opening = d.atTime(span.open()).atZone(ZONE).toInstant();
                    if (opening.isAfter(now)) {
                        return opening;
                    }
                }
            }
            throw new IllegalStateException("No business day found in the next 8 days");
        }

        /** The next opening after now in words, for the after-hours reply: "Mon 8 Dec, 10:00 AM" (IST) */
        public String describeOpening(Instant now) {
            return DateTimeFormatter.ofPattern("EEE d MMM, h:mm a", Locale.ENGLISH).format(nextOpening(now).atZone(ZONE));
        }

        public Instant slaDeadline(Instant now) {
            return (isOpen(now) ? now : nextOpening(now)).plus(FIRST_REPLY_SLA);
        }

        /** Today's close, if the day is open and the close has not passed yet; else null */
        public Instant closeToday(Instant now) {
            ZonedDateTime local = now.atZone(ZONE);
            Span span = open.get(local.getDayOfWeek());
            if (span == null || !local.toLocalTime().isBefore(span.close())) {
                return null;
            }
            return local.toLocalDate().atTime(span.close()).atZone(ZONE).toInstant();
        }

        /**
         * The hours in words, for the after-hours reply: "Mon to Sat, 10:00 AM to 7:00 PM IST". Days that follow each other
         * with the same hours are one group; groups are separated by a semicolon: "Mon to Fri, 10:00 AM to 7:00 PM; Sat,
         * 10:00 AM to 2:00 PM IST". Closed days are left out.
         */
        public String describe() {
            List<String> groups = new ArrayList<>();
            DayOfWeek[] days = DayOfWeek.values();
            int i = 0;
            while (i < days.length) {
                Span span = open.get(days[i]);
                if (span == null) {
                    i++;
                    continue;
                }
                int j = i;
                while (j + 1 < days.length && span.equals(open.get(days[j + 1]))) {
                    j++;
                }
                String range = days[i] == days[j] ? name(days[i]) : name(days[i]) + " to " + name(days[j]);
                groups.add(range + ", " + CLOCK.format(span.open()) + " to " + CLOCK.format(span.close()));
                i = j + 1;
            }
            return String.join("; ", groups) + " IST";
        }

        private static String name(DayOfWeek d) {
            return d.getDisplayName(java.time.format.TextStyle.SHORT, Locale.ENGLISH);
        }
    }
}
