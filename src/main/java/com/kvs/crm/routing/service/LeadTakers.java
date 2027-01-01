package com.kvs.crm.routing.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Who can take a lead (docs/plans/43-single-admin.md, §3). One place for the rule, read by the pool, the queue, calls, manual
 * assignment, the Team page and the KPIs.
 *
 * <p>Lead takers are the active reps, plus the active admins whose "I also take leads" is on (rep_profile.admin_takes_leads).
 * When there is no rep and exactly one admin takes leads, that admin is the <em>solo</em> admin: every lead is theirs, at any
 * hour, with no limits. When nobody takes leads and the account has exactly one active admin, that admin is solo too, so an
 * account of one person works with nothing to set up.
 */
@Component
public class LeadTakers {

    private final JdbcTemplate jdbc;

    public LeadTakers(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The one admin who gets every lead, or empty when the account has reps or more than one lead taker */
    public Optional<UUID> soloAdmin() {
        Integer reps = jdbc.queryForObject(
                "SELECT count(*) FROM common.users WHERE tenant_id = ? AND role = 'REP' AND active", Integer.class, tenant());
        if (reps != null && reps > 0) {
            return Optional.empty();
        }
        List<UUID> switched = switchedOn();
        if (switched.size() == 1) {
            return Optional.of(switched.get(0));
        }
        if (!switched.isEmpty()) {
            return Optional.empty();
        }
        List<UUID> admins = jdbc.queryForList(
                "SELECT id FROM common.users WHERE tenant_id = ? AND role = 'ADMIN' AND active", UUID.class, tenant());
        return admins.size() == 1 ? Optional.of(admins.get(0)) : Optional.empty();
    }

    /** Whether this user is an admin who takes leads: the switch is on, or they are the solo admin */
    public boolean takesLeads(UUID userId) {
        return switchedOn().contains(userId) || soloAdmin().filter(userId::equals).isPresent();
    }

    /** The active admins of this tenant whose "I also take leads" is on */
    public List<UUID> switchedOn() {
        return jdbc.queryForList(
                "SELECT p.user_id FROM rep_profile p JOIN common.users u ON u.id = p.user_id "
                        + "WHERE u.tenant_id = ? AND u.role = 'ADMIN' AND u.active AND p.admin_takes_leads ORDER BY u.name",
                UUID.class, tenant());
    }

    /** The role of a user of this tenant, or null when there is none */
    public String roleOf(UUID userId) {
        List<String> roles = jdbc.queryForList(
                "SELECT role FROM common.users WHERE id = ? AND tenant_id = ?", String.class, userId, tenant());
        return roles.isEmpty() ? null : roles.get(0);
    }

    /**
     * Turns an admin's "I also take leads" on or off. Only an admin, and only for themselves. Turning it off is refused when it
     * would leave nobody to take leads: no rep, and no other admin who takes them.
     */
    public void setSwitch(UserRef caller, boolean on) {
        if (!caller.isAdmin()) {
            throw ApiException.forbidden("admins_only", "Only an admin can take leads in the app");
        }
        if (on) {
            // The flag is set in the insert too: ON CONFLICT alone would leave a new row at the column default (false)
            jdbc.update("INSERT INTO rep_profile (user_id, tenant_id, status, admin_takes_leads) VALUES (?, ?, 'OFFLINE', true) "
                    + "ON CONFLICT (user_id) DO UPDATE SET admin_takes_leads = true", caller.id(), tenant());
            return;
        }
        Integer reps = jdbc.queryForObject(
                "SELECT count(*) FROM common.users WHERE tenant_id = ? AND role = 'REP' AND active", Integer.class, tenant());
        long others = switchedOn().stream().filter(id -> !id.equals(caller.id())).count();
        if ((reps == null || reps == 0) && others == 0) {
            throw ApiException.conflict("only_lead_taker", "You are the only one who takes leads. Add a rep first.");
        }
        jdbc.update("UPDATE rep_profile SET admin_takes_leads = false WHERE user_id = ?", caller.id());
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
