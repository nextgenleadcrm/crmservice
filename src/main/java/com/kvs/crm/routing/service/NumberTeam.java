package com.kvs.crm.routing.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Who answers which business number (docs/plans/35-number-routing.md). A lead goes to the reps of the number it came in on, not to
 * the reps of its branch. Routing, the queue, both kinds of call and the Team page ask here, so the rule is written once.
 *
 * <p>A number is named as the lead names it (deals.entry_number): a WhatsApp phone_number_id, or an ExoPhone starting with "+".
 */
@Component
public class NumberTeam {

    /**
     * The reps a number's leads may go to. {@code chosen} is null when the number is open to every rep: no active rep was chosen
     * for it, the lead has no number, or the number is no longer in Settings.
     */
    public record Team(Set<UUID> chosen) {

        public boolean has(UUID rep) {
            return chosen == null || chosen.contains(rep);
        }

        public boolean openToAll() {
            return chosen == null;
        }
    }

    /** One of the tenant's numbers, with the active reps chosen for it. None chosen: open to every rep. */
    public record NumberRow(String number, String channel, String label, String phone, List<Person> reps) {
    }

    public record Person(UUID userId, String name) {
    }

    private static final Team EVERY_REP = new Team(null);

    /** Only these count for a number: a deactivated rep must not keep its leads from everybody else */
    private static final String ACTIVE_REP = "JOIN common.users u ON u.id = rn.user_id AND u.active AND u.role = 'REP' AND u.tenant_id = ? ";

    private static final String NUMBERS =
            "SELECT phone_number_id AS number, 'WHATSAPP' AS channel, NULLIF(label, '') AS label, display_phone AS phone FROM whatsapp_config "
                    + "UNION ALL SELECT exophone, 'CALL', NULLIF(label, ''), exophone FROM exotel_config ";

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final LeadTakers takers;

    public NumberTeam(JdbcTemplate jdbc, LeadAccess access, LeadTakers takers) {
        this.jdbc = jdbc;
        this.access = access;
        this.takers = takers;
    }

    /**
     * The reps a lead that came in on this number may go to. When reps are chosen for the number, the admins who take leads are
     * in the team too: they answer every number (docs/plans/43-single-admin.md, §5).
     */
    public Team of(String entryNumber) {
        if (entryNumber == null || entryNumber.isBlank()) {
            return EVERY_REP;
        }
        Set<UUID> chosen = new HashSet<>(entryNumber.startsWith("+")
                // Exotel sends the same ExoPhone as 09513886363, 919513886363 or +919513886363: the last 10 digits decide
                ? jdbc.queryForList("SELECT rn.user_id FROM rep_number rn " + ACTIVE_REP
                        + "WHERE right(regexp_replace(rn.exophone, '[^0-9]', '', 'g'), 10) = right(regexp_replace(?, '[^0-9]', '', 'g'), 10)",
                        UUID.class, tenant(), entryNumber)
                : jdbc.queryForList("SELECT rn.user_id FROM rep_number rn " + ACTIVE_REP + "WHERE rn.phone_number_id = ?",
                        UUID.class, tenant(), entryNumber));
        if (chosen.isEmpty()) {
            return EVERY_REP;
        }
        chosen.addAll(takers.switchedOn());
        return new Team(chosen);
    }

    /** The reps a lead may go to */
    public Team ofLead(UUID dealId) {
        return of(jdbc.query("SELECT entry_number FROM deals WHERE id = ?", rs -> rs.next() ? rs.getString(1) : null, dealId));
    }

    /** Every number of the tenant and who answers it, for the rep editor and Settings. Managers and admins. */
    public List<NumberRow> list(UserRef caller) {
        access.requireManager(caller);
        Map<String, List<Person>> reps = new HashMap<>();
        jdbc.query("SELECT COALESCE(rn.phone_number_id, rn.exophone) AS number, u.id, u.name FROM rep_number rn " + ACTIVE_REP
                + "ORDER BY u.name", rs -> {
            reps.computeIfAbsent(rs.getString("number"), k -> new ArrayList<>())
                    .add(new Person(rs.getObject("id", UUID.class), rs.getString("name")));
        }, tenant());
        return jdbc.query(NUMBERS + "ORDER BY channel DESC, label NULLS LAST, phone NULLS LAST, number",
                (rs, i) -> new NumberRow(rs.getString("number"), rs.getString("channel"), rs.getString("label"), rs.getString("phone"),
                        reps.getOrDefault(rs.getString("number"), List.of())));
    }

    /** Which numbers each person was chosen for, for the Team page and the editor */
    public Map<UUID, List<Map<String, Object>>> numbersByUser() {
        Map<UUID, List<Map<String, Object>>> byUser = new HashMap<>();
        jdbc.query("SELECT rn.user_id, n.* FROM rep_number rn JOIN (" + NUMBERS + ") n ON n.number = COALESCE(rn.phone_number_id, rn.exophone) "
                + "ORDER BY n.channel DESC, n.label NULLS LAST, n.phone NULLS LAST, n.number", rs -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("number", rs.getString("number"));
            m.put("channel", rs.getString("channel"));
            m.put("label", rs.getString("label"));
            m.put("phone", rs.getString("phone"));
            byUser.computeIfAbsent(rs.getObject("user_id", UUID.class), k -> new ArrayList<>()).add(m);
        });
        return byUser;
    }

    /** Replaces the numbers a rep answers. UserAdminService has checked that the caller may change this rep. */
    @Transactional
    public void replace(UUID rep, List<String> numbers) {
        Set<String> wanted = new LinkedHashSet<>(numbers == null ? List.<String>of() : numbers);
        Map<String, String> channels = new HashMap<>();
        jdbc.query(NUMBERS, rs -> {
            channels.put(rs.getString("number"), rs.getString("channel"));
        });
        if (!channels.keySet().containsAll(wanted)) {
            throw ApiException.badRequest("number_not_found", "One of the numbers is not connected.");
        }
        String tenant = tenant();
        jdbc.update("DELETE FROM rep_number WHERE user_id = ?", rep);
        for (String number : wanted) {
            boolean whatsapp = "WHATSAPP".equals(channels.get(number));
            jdbc.update("INSERT INTO rep_number (user_id, phone_number_id, exophone, tenant_id) VALUES (?, ?, ?, ?)",
                    rep, whatsapp ? number : null, whatsapp ? null : number, tenant);
        }
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
