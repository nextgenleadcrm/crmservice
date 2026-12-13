package com.kvs.crm.campaign.service;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Who a broadcast reaches (docs/plans/17-broadcasts.md, "Audience resolution"). One SQL builder serves the count, the
 * samples and, in Phase 2, the recipient rows, so the number on screen is the number sent.
 *
 * <p>A contact is in the audience when they have a conversation at a branch the sender may see (admins: every branch;
 * managers: their own) and match the filters. Of those, only the ones that are {@code ok} receive it; the rest are
 * counted by reason: no phone, never wrote to us (no consent), opted out, or got a marketing broadcast in the last 7 days.
 */
@Service
public class AudienceQuery {

    /** At most one marketing broadcast per contact in this time (plan 17, decision 5) */
    public static final Duration FREQUENCY_CAP = Duration.ofDays(7);

    static final Set<String> LEAD_STATUSES = Set.of("open", "won", "lost", "none");

    /**
     * The step-2 filters. Every list is optional; an empty list means "any". Days are whole days.
     *
     * @param branchIds   conversation at one of these branches (must be the sender's)
     * @param products    a lead (any status) with one of these product codes
     * @param leadStatus  "open", "won", "lost", or "none" (no lead at all); any of the chosen
     * @param stages      an open lead at one of these stage codes (NEW, CONTACTED, QUALIFIED, FOLLOW_UP)
     * @param languages   contact language codes
     * @param lastMessageWithinDays    last message in the last N days
     * @param lastMessageOlderThanDays last message more than N days ago
     */
    public record Audience(List<UUID> branchIds, List<String> products, List<String> leadStatus, List<String> stages,
                           List<String> languages, Integer lastMessageWithinDays, Integer lastMessageOlderThanDays) {

        public static Audience any() {
            return new Audience(List.of(), List.of(), List.of(), List.of(), List.of(), null, null);
        }
    }

    /** How many receive it, and how many are left out and why */
    public record Count(int eligible, int noPhone, int noConsent, int optedOut, int recentlySent, int eligibleWithoutName) {
        public int matched() {
            return eligible + noPhone + noConsent + optedOut + recentlySent;
        }
    }

    /** One contact who would receive it */
    public record Member(UUID contactId, String name, String phone, String language) {
    }

    /** The SQL for one audience: a FROM/WHERE clause over contacts c with a {@code cls} column, and its arguments */
    record Built(String sql, List<Object> args) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public AudienceQuery(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Counts the audience by reason. {@code marketing} turns the 7-day cap on (decision 8: Utility is not capped). */
    public Count count(UserRef caller, Audience audience, boolean marketing) {
        Built b = build(caller, audience, marketing);
        Map<String, Integer> byClass = new LinkedHashMap<>();
        int[] noName = {0};
        jdbc.query("SELECT cls, no_name, count(*) AS n FROM (" + b.sql() + ") x GROUP BY cls, no_name", rs -> {
            int n = rs.getInt("n");
            byClass.merge(rs.getString("cls"), n, Integer::sum);
            if ("ok".equals(rs.getString("cls")) && rs.getBoolean("no_name")) {
                noName[0] += n;
            }
        }, b.args().toArray());
        return new Count(byClass.getOrDefault("ok", 0), byClass.getOrDefault("noPhone", 0),
                byClass.getOrDefault("noConsent", 0), byClass.getOrDefault("optedOut", 0),
                byClass.getOrDefault("recentlySent", 0), noName[0]);
    }

    /** Contacts who would receive it, most recently active first */
    public List<Member> members(UserRef caller, Audience audience, boolean marketing, int limit) {
        Built b = build(caller, audience, marketing);
        List<Object> args = new ArrayList<>(b.args());
        args.add(limit);
        return jdbc.query("SELECT id, name, phone, language FROM (" + b.sql() + ") x WHERE cls = 'ok' "
                        + "ORDER BY last_message_at DESC NULLS LAST, id LIMIT ?",
                (rs, i) -> new Member(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("phone"),
                        rs.getString("language")), args.toArray());
    }

    /** The branches the caller may send to: every branch for an admin, their own for a manager */
    public List<UUID> branchesOf(UserRef caller) {
        return caller.isAdmin()
                ? jdbc.queryForList("SELECT id FROM branch", UUID.class)
                : jdbc.queryForList("SELECT branch_id FROM user_branch WHERE user_id = ?", UUID.class, caller.id());
    }

    Built build(UserRef caller, Audience a, boolean marketing) {
        Audience audience = a == null ? Audience.any() : a;
        List<UUID> allowed = branchesOf(caller);
        List<UUID> branches = allowed;
        if (audience.branchIds() != null && !audience.branchIds().isEmpty()) {
            for (UUID id : audience.branchIds()) {
                if (!allowed.contains(id)) {
                    throw ApiException.forbidden("branch_not_yours", "You can only send to the branches you work at.");
                }
            }
            branches = audience.branchIds();
        }
        String scope = uuidArray(branches);
        List<Object> args = new ArrayList<>();

        Timestamp capFrom = Timestamp.from(clock.instant().minus(FREQUENCY_CAP));
        StringBuilder sql = new StringBuilder("SELECT c.id, c.name, c.phone, c.language, ")
                .append("(SELECT max(cv.last_message_at) FROM conversations cv WHERE cv.contact_id = c.id ")
                .append("AND cv.branch_id = ANY(CAST(? AS uuid[]))) AS last_message_at, ")
                .append("COALESCE(btrim(c.name), '') = '' AS no_name, ")
                .append("CASE WHEN c.phone = '' THEN 'noPhone' ")
                .append("WHEN c.consent_at IS NULL THEN 'noConsent' ")
                .append("WHEN c.opted_out_at IS NOT NULL THEN 'optedOut' ")
                .append("WHEN CAST(? AS boolean) AND EXISTS (SELECT 1 FROM broadcast_recipient br JOIN broadcast b ON b.id = br.broadcast_id ")
                .append("LEFT JOIN whatsapp_template t ON t.id = b.template_id ")
                .append("WHERE br.contact_id = c.id AND br.status <> 'failed' AND br.created_at > ? ")
                .append("AND COALESCE(t.category, 'MARKETING') = 'MARKETING') THEN 'recentlySent' ")
                .append("ELSE 'ok' END AS cls ")
                .append("FROM contacts c WHERE EXISTS (SELECT 1 FROM conversations cvs WHERE cvs.contact_id = c.id ")
                .append("AND cvs.branch_id = ANY(CAST(? AS uuid[])))");
        args.add(scope);
        args.add(marketing);
        args.add(capFrom);
        args.add(scope);

        List<String> products = clean(audience.products());
        if (!products.isEmpty()) {
            sql.append(" AND EXISTS (SELECT 1 FROM deals d WHERE d.contact_id = c.id AND d.branch_id = ANY(CAST(? AS uuid[])) ")
                    .append("AND d.product = ANY(CAST(? AS text[])))");
            args.add(scope);
            args.add(textArray(products));
        }
        List<String> statuses = clean(audience.leadStatus());
        if (!statuses.isEmpty()) {
            for (String s : statuses) {
                if (!LEAD_STATUSES.contains(s)) {
                    throw ApiException.badRequest("bad_lead_status", "Lead status is open, won, lost or none");
                }
            }
            List<String> parts = new ArrayList<>();
            List<String> real = statuses.stream().filter(s -> !"none".equals(s)).toList();
            if (!real.isEmpty()) {
                parts.add("EXISTS (SELECT 1 FROM deals d WHERE d.contact_id = c.id AND d.branch_id = ANY(CAST(? AS uuid[])) "
                        + "AND d.status = ANY(CAST(? AS text[])))");
                args.add(scope);
                args.add(textArray(real));
            }
            if (statuses.contains("none")) {
                parts.add("NOT EXISTS (SELECT 1 FROM deals d WHERE d.contact_id = c.id AND d.branch_id = ANY(CAST(? AS uuid[])))");
                args.add(scope);
            }
            sql.append(" AND (").append(String.join(" OR ", parts)).append(")");
        }
        List<String> stages = clean(audience.stages());
        if (!stages.isEmpty()) {
            sql.append(" AND EXISTS (SELECT 1 FROM deals d JOIN pipeline_stages s ON s.id = d.stage_id WHERE d.contact_id = c.id ")
                    .append("AND d.status = 'open' AND d.branch_id = ANY(CAST(? AS uuid[])) AND s.code = ANY(CAST(? AS text[])))");
            args.add(scope);
            args.add(textArray(stages));
        }
        List<String> languages = clean(audience.languages());
        if (!languages.isEmpty()) {
            sql.append(" AND c.language = ANY(CAST(? AS text[]))");
            args.add(textArray(languages));
        }
        Integer within = audience.lastMessageWithinDays();
        Integer older = audience.lastMessageOlderThanDays();
        if ((within != null && within < 1) || (older != null && older < 1)) {
            throw ApiException.badRequest("bad_days", "Days are a whole number of 1 or more");
        }
        if (within != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM conversations cvw WHERE cvw.contact_id = c.id ")
                    .append("AND cvw.branch_id = ANY(CAST(? AS uuid[])) AND cvw.last_message_at > ?)");
            args.add(scope);
            args.add(Timestamp.from(clock.instant().minus(Duration.ofDays(within))));
        }
        if (older != null) {
            sql.append(" AND NOT EXISTS (SELECT 1 FROM conversations cvo WHERE cvo.contact_id = c.id ")
                    .append("AND cvo.branch_id = ANY(CAST(? AS uuid[])) AND cvo.last_message_at > ?)");
            args.add(scope);
            args.add(Timestamp.from(clock.instant().minus(Duration.ofDays(older))));
        }
        return new Built(sql.toString(), args);
    }

    private static List<String> clean(List<String> values) {
        return values == null ? List.of() : values.stream().filter(v -> v != null && !v.isBlank()).map(String::trim).distinct().toList();
    }

    /** A Postgres array literal of uuids. UUIDs need no quoting. */
    static String uuidArray(List<UUID> ids) {
        return ids.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
    }

    /** A Postgres text array literal, each value quoted and escaped */
    static String textArray(List<String> values) {
        return values.stream().map(v -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
                .collect(Collectors.joining(",", "{", "}"));
    }
}
