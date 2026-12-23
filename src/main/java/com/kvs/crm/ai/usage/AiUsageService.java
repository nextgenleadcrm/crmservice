package com.kvs.crm.ai.usage;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** What the tenant's AI calls used, for its admins. Days are India days, today included. */
@Service
public class AiUsageService {

    private static final List<Integer> RANGES = List.of(7, 30, 90);
    private static final String SUMS = "count(*) AS calls, COALESCE(sum(input_tokens), 0) AS input, COALESCE(sum(output_tokens), 0) AS output, "
            + "COALESCE(sum(cache_write_tokens), 0) AS cache_write, COALESCE(sum(cache_read_tokens), 0) AS cache_read ";

    /** The figures of one line. {@code key} is the day, the mode, the model or the outcome; {@code provider} is set for models only. */
    public record Line(String key, String provider, long calls, long inputTokens, long outputTokens, long cacheWriteTokens, long cacheReadTokens) {
    }

    /** {@code byDay} has a line for every day of the range, also the empty ones */
    public record Summary(int days, Line total, List<Line> byDay, List<Line> byMode, List<Line> byModel, List<Line> byOutcome) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final Clock clock;

    public AiUsageService(JdbcTemplate jdbc, LeadAccess access, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
    }

    public Summary summary(UserRef caller, int days) {
        access.requireAdmin(caller);
        if (!RANGES.contains(days)) {
            throw ApiException.badRequest("bad_range", "days must be 7, 30 or 90");
        }
        LocalDate today = clock.instant().atZone(BusinessHours.ZONE).toLocalDate();
        LocalDate first = today.minusDays(days - 1L);
        Timestamp from = Timestamp.from(first.atStartOfDay(BusinessHours.ZONE).toInstant());

        Map<String, Line> used = group("to_char(created_at AT TIME ZONE '" + BusinessHours.ZONE + "', 'YYYY-MM-DD')", "NULL", from).stream()
                .collect(Collectors.toMap(Line::key, Function.identity()));
        List<Line> byDay = first.datesUntil(today.plusDays(1)).map(LocalDate::toString)
                .map(day -> used.getOrDefault(day, new Line(day, null, 0, 0, 0, 0, 0))).toList();
        Line total = jdbc.queryForObject("SELECT NULL AS key, NULL AS provider, " + SUMS + "FROM ai_usage_log WHERE created_at >= ?", LINE, from);
        return new Summary(days, total, byDay, group("mode", "NULL", from), group("model", "provider", from), group("outcome", "NULL", from));
    }

    /** The two columns are ours, never a caller's text */
    private List<Line> group(String key, String provider, Timestamp from) {
        return jdbc.query("SELECT " + key + " AS key, " + provider + " AS provider, " + SUMS
                + "FROM ai_usage_log WHERE created_at >= ? GROUP BY 1, 2 ORDER BY calls DESC, 1", LINE, from);
    }

    private static final RowMapper<Line> LINE = (rs, i) -> new Line(rs.getString("key"), rs.getString("provider"), rs.getLong("calls"),
            rs.getLong("input"), rs.getLong("output"), rs.getLong("cache_write"), rs.getLong("cache_read"));
}
