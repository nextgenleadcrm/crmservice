package com.kvs.crm.routing.service;

import com.kvs.core.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Every lead taker's load, shift state and skills, read in a fixed number of queries for all of them together. The takers are
 * the online reps and the admins who take leads (LeadTakers); when the account has one person, that admin is the whole pool.
 */
@Component
public class LoadCalculator {

    /** The limits of an admin who has no rep_profile row yet: the column defaults */
    private static final int DEFAULT_MAX_ACTIVE = 30;
    private static final int DEFAULT_MAX_NEW_PER_HOUR = 8;

    private final JdbcTemplate jdbc;
    private final NumberTeam numbers;
    private final LeadTakers takers;
    private final BusinessHours hours;

    public LoadCalculator(JdbcTemplate jdbc, NumberTeam numbers, LeadTakers takers, BusinessHours hours) {
        this.jdbc = jdbc;
        this.numbers = numbers;
        this.takers = takers;
        this.hours = hours;
    }

    /**
     * The online reps who answer the number (NumberTeam), or every online rep when the number is open to all, and the admins who
     * take leads. A lead is only ever routed to the reps of the number it came in on; its branch does not matter (plan 35). When
     * the account has one person (LeadTakers.soloAdmin), that admin is the only entry: the number, the status and the hours do not
     * matter to them.
     */
    public List<RepLoad> snapshot(Instant now, String entryNumber) {
        Optional<UUID> solo = takers.soloAdmin();
        if (solo.isPresent()) {
            return List.of(soloLoad(solo.get(), now));
        }
        NumberTeam.Team team = numbers.of(entryNumber);
        Set<UUID> inShift = inShift(now);
        Map<UUID, Set<String>> skills = skills();

        List<Base> bases = jdbc.query(
                "SELECT p.user_id, u.role, p.max_active_leads, p.max_new_per_hour, p.weight, p.last_assigned_at, "
                        + "(SELECT count(*) FROM deals d WHERE d.assigned_to = p.user_id AND d.status = 'open') AS active_leads, "
                        + "(SELECT count(*) FROM assignment a WHERE a.to_user_id = p.user_id AND a.reason <> 'STICKY' AND a.created_at > ?) AS new_last_hour "
                        + "FROM rep_profile p JOIN common.users u ON u.id = p.user_id "
                        // common.users holds every tenant's users: a rep_profile row left behind for a user who now belongs to
                        // another tenant must never put that user in this tenant's pool. An admin counts only with the switch on
                        + "WHERE p.status = 'ONLINE' AND u.active AND u.tenant_id = ? "
                        + "AND (u.role = 'REP' OR (u.role = 'ADMIN' AND p.admin_takes_leads))",
                (rs, i) -> new Base(
                        rs.getObject("user_id", UUID.class),
                        "ADMIN".equals(rs.getString("role")),
                        rs.getInt("max_active_leads"),
                        rs.getInt("max_new_per_hour"),
                        rs.getBigDecimal("weight"),
                        rs.getTimestamp("last_assigned_at") == null ? null : rs.getTimestamp("last_assigned_at").toInstant(),
                        rs.getInt("active_leads"),
                        rs.getInt("new_last_hour")),
                Timestamp.from(now.minus(Duration.ofHours(1))), tenant());

        List<RepLoad> loads = new ArrayList<>();
        Boolean adminOpen = null;
        for (Base b : bases) {
            if (!team.has(b.userId())) {
                continue;
            }
            boolean on;
            if (b.admin()) {
                // An admin who takes leads works the business hours: there is no rep_shift for them
                if (adminOpen == null) {
                    adminOpen = hours.isOpen(now);
                }
                on = adminOpen;
            } else {
                on = inShift.contains(b.userId());
            }
            loads.add(new RepLoad(b.userId(), b.maxActive(), b.weight(), b.activeLeads(), b.newLastHour(),
                    b.maxNewPerHour(), b.lastAssignedAt(), skills.getOrDefault(b.userId(), Set.of()), on, !b.admin()));
        }
        return loads;
    }

    /** The solo admin as the only entry: no status, no shift, no limits, and no number rule */
    private RepLoad soloLoad(UUID admin, Instant now) {
        List<Base> rows = jdbc.query(
                "SELECT COALESCE(p.max_active_leads, ?) AS max_active_leads, COALESCE(p.max_new_per_hour, ?) AS max_new_per_hour, "
                        + "COALESCE(p.weight, 1.00) AS weight, p.last_assigned_at, "
                        + "(SELECT count(*) FROM deals d WHERE d.assigned_to = u.id AND d.status = 'open') AS active_leads, "
                        + "(SELECT count(*) FROM assignment a WHERE a.to_user_id = u.id AND a.reason <> 'STICKY' AND a.created_at > ?) AS new_last_hour "
                        + "FROM common.users u LEFT JOIN rep_profile p ON p.user_id = u.id WHERE u.id = ?",
                (rs, i) -> new Base(admin, true, rs.getInt("max_active_leads"), rs.getInt("max_new_per_hour"), rs.getBigDecimal("weight"),
                        rs.getTimestamp("last_assigned_at") == null ? null : rs.getTimestamp("last_assigned_at").toInstant(),
                        rs.getInt("active_leads"), rs.getInt("new_last_hour")),
                DEFAULT_MAX_ACTIVE, DEFAULT_MAX_NEW_PER_HOUR, Timestamp.from(now.minus(Duration.ofHours(1))), admin);
        Base b = rows.get(0);
        return new RepLoad(admin, b.maxActive(), b.weight(), b.activeLeads(), b.newLastHour(), b.maxNewPerHour(), b.lastAssignedAt(),
                skills().getOrDefault(admin, Set.of()), true, false);
    }

    /** Whether the user takes leads in shift now: an admin who takes leads by the business hours, a rep by their own shift */
    public boolean inShift(UUID userId, Instant now) {
        if (takers.takesLeads(userId)) {
            return hours.isOpen(now);
        }
        return inShift(now).contains(userId);
    }

    /** The skills of every user, as "TYPE:code" */
    private Map<UUID, Set<String>> skills() {
        Map<UUID, Set<String>> skills = new HashMap<>();
        jdbc.query("SELECT rs.user_id, s.type, s.code FROM rep_skill rs JOIN skill s ON s.id = rs.skill_id", rs -> {
            skills.computeIfAbsent(rs.getObject("user_id", UUID.class), k -> new HashSet<>())
                    .add(rs.getString("type") + ":" + rs.getString("code"));
        });
        return skills;
    }

    private Set<UUID> inShift(Instant now) {
        LocalDateTime local = now.atZone(BusinessHours.ZONE).toLocalDateTime();
        Time time = Time.valueOf(local.toLocalTime());
        return new HashSet<>(jdbc.queryForList(
                "SELECT DISTINCT user_id FROM rep_shift WHERE day_of_week = ? AND start_time <= ? AND end_time > ?",
                UUID.class, local.getDayOfWeek().getValue(), time, time));
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }

    private record Base(UUID userId, boolean admin, int maxActive, int maxNewPerHour, BigDecimal weight, Instant lastAssignedAt,
                        int activeLeads, int newLastHour) {
    }
}
