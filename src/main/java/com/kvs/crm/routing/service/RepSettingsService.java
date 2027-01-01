package com.kvs.crm.routing.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Time;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * A rep's shifts and skills, and the skill list a manager picks from. Capacity is kept in rep_profile and changed
 * through the routing manager controller.
 */
@Service
public class RepSettingsService {

    /** One weekly shift. dayOfWeek is ISO: 1 = Monday, 7 = Sunday. Times look like "10:00". */
    public record Shift(int dayOfWeek, String start, String end) {
    }

    private record Parsed(int day, LocalTime start, LocalTime end) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final NumberTeam numbers;

    public RepSettingsService(JdbcTemplate jdbc, LeadAccess access, NumberTeam numbers) {
        this.jdbc = jdbc;
        this.access = access;
        this.numbers = numbers;
    }

    /** Every skill in the tenant, for the manager's checklist */
    public List<Map<String, Object>> skillCatalogue(UserRef caller) {
        access.requireManager(caller);
        return jdbc.queryForList("SELECT id, type, code, label FROM skill ORDER BY type, code");
    }

    /** Every active doctor, for the manager's doctor checklist */
    public List<Map<String, Object>> doctorCatalogue(UserRef caller) {
        access.requireManager(caller);
        return jdbc.queryForList("SELECT id, name, speciality FROM doctor WHERE active ORDER BY name");
    }

    /** A rep's name, status, capacity, shifts, skills, doctors and numbers */
    public Map<String, Object> settings(UserRef caller, UUID userId) {
        access.requireManager(caller);
        List<Map<String, Object>> profile = jdbc.queryForList(
                "SELECT u.name, u.email, u.phone_e164 AS phone, p.status, p.max_active_leads, p.max_new_per_hour, p.weight "
                        + "FROM rep_profile p JOIN common.users u ON u.id = p.user_id WHERE p.user_id = ? AND u.tenant_id = ?",
                userId, tenant());
        if (profile.isEmpty()) {
            throw ApiException.notFound();
        }
        Map<String, Object> row = profile.get(0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("userId", userId);
        out.put("name", row.get("name"));
        out.put("email", row.get("email"));
        out.put("phone", row.get("phone"));
        out.put("status", row.get("status"));
        out.put("maxActiveLeads", row.get("max_active_leads"));
        out.put("maxNewPerHour", row.get("max_new_per_hour"));
        out.put("weight", row.get("weight"));
        out.put("shifts", jdbc.queryForList(
                "SELECT day_of_week AS \"dayOfWeek\", to_char(start_time, 'HH24:MI') AS \"start\", "
                        + "to_char(end_time, 'HH24:MI') AS \"end\" "
                        + "FROM rep_shift WHERE user_id = ? ORDER BY day_of_week, start_time", userId));
        out.put("skills", jdbc.queryForList(
                "SELECT s.id, s.type, s.code, s.label FROM rep_skill rs JOIN skill s ON s.id = rs.skill_id "
                        + "WHERE rs.user_id = ? ORDER BY s.type, s.code", userId));
        out.put("doctors", jdbc.queryForList(
                "SELECT d.id, d.name, d.speciality FROM rep_doctor rd JOIN doctor d ON d.id = rd.doctor_id "
                        + "WHERE rd.user_id = ? ORDER BY d.name", userId));
        out.put("numbers", numbers.numbersByUser().getOrDefault(userId, List.of()));
        return out;
    }

    /** Replaces all of a rep's doctors. Each id must be a doctor of this tenant. */
    @Transactional
    public void replaceDoctors(UserRef caller, UUID userId, List<UUID> doctorIds) {
        access.requireManager(caller);
        requireRep(userId);
        Set<UUID> unique = new LinkedHashSet<>(doctorIds == null ? List.<UUID>of() : doctorIds);
        if (!unique.isEmpty()) {
            String placeholders = String.join(",", Collections.nCopies(unique.size(), "?"));
            Long found = jdbc.queryForObject("SELECT count(*) FROM doctor WHERE id IN (" + placeholders + ")",
                    Long.class, unique.toArray());
            if (found == null || found != unique.size()) {
                throw ApiException.badRequest("unknown_doctor", "One of the doctors does not exist");
            }
        }
        String tenant = tenant();
        jdbc.update("DELETE FROM rep_doctor WHERE user_id = ?", userId);
        for (UUID doctor : unique) {
            jdbc.update("INSERT INTO rep_doctor (user_id, doctor_id, tenant_id) VALUES (?, ?, ?)", userId, doctor, tenant);
        }
    }

    /** Replaces all of a rep's weekly shifts. Each shift must end after it starts, and shifts on one day may not overlap. */
    @Transactional
    public void replaceShifts(UserRef caller, UUID userId, List<Shift> shifts) {
        access.requireManager(caller);
        requireRep(userId);
        List<Parsed> parsed = new ArrayList<>();
        for (Shift s : shifts == null ? List.<Shift>of() : shifts) {
            if (s.dayOfWeek() < 1 || s.dayOfWeek() > 7) {
                throw ApiException.badRequest("bad_shift", "The day must be 1 (Monday) to 7 (Sunday)");
            }
            LocalTime start = parseTime(s.start());
            LocalTime end = parseTime(s.end());
            if (!end.isAfter(start)) {
                throw ApiException.badRequest("bad_shift", "A shift must end after it starts");
            }
            parsed.add(new Parsed(s.dayOfWeek(), start, end));
        }
        for (int i = 0; i < parsed.size(); i++) {
            for (int j = i + 1; j < parsed.size(); j++) {
                Parsed a = parsed.get(i);
                Parsed b = parsed.get(j);
                if (a.day() == b.day() && a.start().isBefore(b.end()) && b.start().isBefore(a.end())) {
                    throw ApiException.badRequest("bad_shift", "Shifts on the same day may not overlap");
                }
            }
        }
        String tenant = tenant();
        jdbc.update("DELETE FROM rep_shift WHERE user_id = ?", userId);
        for (Parsed p : parsed) {
            jdbc.update("INSERT INTO rep_shift (tenant_id, user_id, day_of_week, start_time, end_time) VALUES (?, ?, ?, ?, ?)",
                    tenant, userId, p.day(), Time.valueOf(p.start()), Time.valueOf(p.end()));
        }
    }

    /** Replaces all of a rep's skills with the given skill ids */
    @Transactional
    public void replaceSkills(UserRef caller, UUID userId, List<UUID> skillIds) {
        access.requireManager(caller);
        requireRep(userId);
        Set<UUID> unique = new LinkedHashSet<>(skillIds == null ? List.<UUID>of() : skillIds);
        if (!unique.isEmpty()) {
            String placeholders = String.join(",", Collections.nCopies(unique.size(), "?"));
            Long found = jdbc.queryForObject("SELECT count(*) FROM skill WHERE id IN (" + placeholders + ")",
                    Long.class, unique.toArray());
            if (found == null || found != unique.size()) {
                throw ApiException.badRequest("unknown_skill", "One of the skills does not exist");
            }
        }
        String tenant = tenant();
        jdbc.update("DELETE FROM rep_skill WHERE user_id = ?", userId);
        for (UUID skill : unique) {
            jdbc.update("INSERT INTO rep_skill (user_id, skill_id, tenant_id) VALUES (?, ?, ?)", userId, skill, tenant);
        }
    }

    private void requireRep(UUID userId) {
        // The rep must also be this tenant's user: a rep_profile row can outlive a user's move to another tenant
        Long n = jdbc.queryForObject("SELECT count(*) FROM rep_profile p JOIN common.users u ON u.id = p.user_id "
                + "WHERE p.user_id = ? AND u.tenant_id = ?", Long.class, userId, tenant());
        if (n == null || n == 0) {
            throw ApiException.notFound();
        }
    }

    private static LocalTime parseTime(String value) {
        if (value == null) {
            throw ApiException.badRequest("bad_time", "Each shift needs a start and an end time");
        }
        try {
            return LocalTime.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest("bad_time", "Times look like 10:00");
        }
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
