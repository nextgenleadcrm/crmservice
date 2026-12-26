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
import java.util.Set;
import java.util.UUID;

/** Every online rep's load, shift state and skills, read in a fixed number of queries for all reps together */
@Component
public class LoadCalculator {

    private final JdbcTemplate jdbc;
    private final NumberTeam numbers;

    public LoadCalculator(JdbcTemplate jdbc, NumberTeam numbers) {
        this.jdbc = jdbc;
        this.numbers = numbers;
    }

    /**
     * The online reps who answer the number (NumberTeam), or every online rep when the number is open to all. A lead is only ever
     * routed to the reps of the number it came in on; its branch does not matter (docs/plans/35-number-routing.md).
     */
    public List<RepLoad> snapshot(Instant now, String entryNumber) {
        NumberTeam.Team team = numbers.of(entryNumber);
        Set<UUID> inShift = inShift(now);

        Map<UUID, Set<String>> skills = new HashMap<>();
        jdbc.query("SELECT rs.user_id, s.type, s.code FROM rep_skill rs JOIN skill s ON s.id = rs.skill_id", rs -> {
            skills.computeIfAbsent(rs.getObject("user_id", UUID.class), k -> new HashSet<>())
                    .add(rs.getString("type") + ":" + rs.getString("code"));
        });

        List<Base> bases = jdbc.query(
                "SELECT p.user_id, p.max_active_leads, p.max_new_per_hour, p.weight, p.last_assigned_at, "
                        + "(SELECT count(*) FROM deals d WHERE d.assigned_to = p.user_id AND d.status = 'open') AS active_leads, "
                        + "(SELECT count(*) FROM assignment a WHERE a.to_user_id = p.user_id AND a.reason <> 'STICKY' AND a.created_at > ?) AS new_last_hour "
                        + "FROM rep_profile p JOIN common.users u ON u.id = p.user_id "
                        // common.users holds every tenant's users: a rep_profile row left behind for a user who now belongs to
                        // another tenant must never put that user in this tenant's pool
                        + "WHERE p.status = 'ONLINE' AND u.active AND u.role = 'REP' AND u.tenant_id = ?",
                (rs, i) -> new Base(
                        rs.getObject("user_id", UUID.class),
                        rs.getInt("max_active_leads"),
                        rs.getInt("max_new_per_hour"),
                        rs.getBigDecimal("weight"),
                        rs.getTimestamp("last_assigned_at") == null ? null : rs.getTimestamp("last_assigned_at").toInstant(),
                        rs.getInt("active_leads"),
                        rs.getInt("new_last_hour")),
                Timestamp.from(now.minus(Duration.ofHours(1))), tenant());

        List<RepLoad> loads = new ArrayList<>();
        for (Base b : bases) {
            if (!team.has(b.userId())) {
                continue;
            }
            loads.add(new RepLoad(b.userId(), b.maxActive(), b.weight(), b.activeLeads(), b.newLastHour(),
                    b.maxNewPerHour(), b.lastAssignedAt(), skills.getOrDefault(b.userId(), Set.of()),
                    inShift.contains(b.userId())));
        }
        return loads;
    }

    /** Whether the user is in shift now, ONLINE or not */
    public boolean inShift(UUID userId, Instant now) {
        return inShift(now).contains(userId);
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

    private record Base(UUID userId, int maxActive, int maxNewPerHour, BigDecimal weight, Instant lastAssignedAt,
                        int activeLeads, int newLastHour) {
    }
}
