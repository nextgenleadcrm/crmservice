package com.kvs.crm.routing;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.analytic.KpiService;
import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.LeadTakers;
import com.kvs.crm.routing.service.LoadCalculator;
import com.kvs.crm.routing.service.ManualAssignService;
import com.kvs.crm.routing.service.PresenceService;
import com.kvs.crm.routing.service.QueueDrain;
import com.kvs.crm.routing.service.RepLoad;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.routing.service.RoutingResult;
import com.kvs.crm.routing.service.RoutingTick;
import com.kvs.crm.routing.service.TeamBoard;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.cleanTenantLeads;
import static com.kvs.crm.routing.RoutingFixtures.nextPhone;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * One person who answers every lead (docs/plans/43-single-admin.md) on the tenant Shobha Developer, which has one active user,
 * its admin. Its schema is shobhadata on the test database; it has no rep, so no seeded account is touched. A test that adds a
 * rep or an admin removes them again (new-solo-*@acme.example.test).
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class SoloAdminIT {

    static final String TENANT = "b55099ad-6276-40cb-9afb-d6fe7d0f67a6";   // Shobha Developer
    static final String SCHEMA = "shobhadata";
    static final Instant MON_11 = TestClockConfig.MONDAY_11_IST;        // Mon 11:00 IST: open
    static final Instant MON_21 = Instant.parse("2026-12-07T15:30:00Z"); // Mon 21:00 IST: closed
    static final Instant SUN_11 = Instant.parse("2026-12-06T05:30:00Z"); // Sun 11:00 IST: closed all day
    static final String NEW_USERS = "new-solo-%@acme.example.test";

    @Autowired RoutingEngine engine;
    @Autowired RoutingTick tick;
    @Autowired QueueDrain drain;
    @Autowired LoadCalculator loads;
    @Autowired LeadTakers takers;
    @Autowired PresenceService presence;
    @Autowired ManualAssignService assigns;
    @Autowired UserAdminService users;
    @Autowired TeamBoard board;
    @Autowired KpiService kpis;
    @Autowired JdbcTemplate jdbc;

    UUID admin;
    UserRef adminRef;
    String adminName;
    private boolean adminHadProfile;

    @BeforeEach
    void oneAdminOnly() {
        cleanAll();
        assertThat(jdbc.queryForList("SELECT id FROM common.users WHERE tenant_id = ? AND role = 'ADMIN' AND active", UUID.class, TENANT))
                .as("Shobha Developer has exactly one active admin").hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM common.users WHERE tenant_id = ? AND role = 'REP' AND active",
                Integer.class, TENANT)).as("Shobha Developer has no active rep").isZero();
        admin = jdbc.queryForObject("SELECT id FROM common.users WHERE tenant_id = ? AND role = 'ADMIN' AND active", UUID.class, TENANT);
        adminName = jdbc.queryForObject("SELECT name FROM common.users WHERE id = ?", String.class, admin);
        adminRef = new UserRef(admin, "ADMIN");
        adminHadProfile = jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".rep_profile WHERE user_id = ?", Integer.class, admin) > 0;
        jdbc.update("UPDATE " + SCHEMA + ".rep_profile SET admin_takes_leads = false WHERE user_id = ?", admin);
    }

    @AfterEach
    void putBack() {
        cleanAll();
        if (adminHadProfile) {
            jdbc.update("UPDATE " + SCHEMA + ".rep_profile SET admin_takes_leads = false WHERE user_id = ?", admin);
        } else {
            jdbc.update("DELETE FROM " + SCHEMA + ".rep_profile WHERE user_id = ?", admin);
        }
    }

    private void cleanAll() {
        cleanTenantLeads(jdbc, SCHEMA);
        removeNewUsers();
    }

    private void removeNewUsers() {
        String ids = "(SELECT id FROM common.users WHERE email LIKE '" + NEW_USERS + "')";
        jdbc.update("DELETE FROM " + SCHEMA + ".user_audit WHERE target_id IN " + ids + " OR actor_id IN " + ids);
        jdbc.update("DELETE FROM " + SCHEMA + ".rep_shift WHERE user_id IN " + ids);
        jdbc.update("DELETE FROM " + SCHEMA + ".rep_number WHERE user_id IN " + ids);
        jdbc.update("DELETE FROM " + SCHEMA + ".user_branch WHERE user_id IN " + ids);
        jdbc.update("DELETE FROM " + SCHEMA + ".rep_profile WHERE user_id IN " + ids);
        jdbc.update("DELETE FROM common.users WHERE email LIKE '" + NEW_USERS + "'");
    }

    /* ---- data, in this tenant's schema ---- */

    private UUID contact(String language) {
        return jdbc.queryForObject("INSERT INTO " + SCHEMA + ".contacts (tenant_id, phone, name, language) VALUES (?, ?, ?, ?) RETURNING id",
                UUID.class, TENANT, nextPhone(), "Test lead", language);
    }

    /** An open lead on the Leads pipeline at stage NEW, with no owner */
    private UUID newLead(String language, String product) {
        UUID contact = contact(language);
        UUID pipeline = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".pipelines WHERE code = 'LEADS'", UUID.class);
        UUID stage = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".pipeline_stages WHERE pipeline_id = ? AND code = 'NEW'", UUID.class, pipeline);
        UUID branch = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".branch ORDER BY created_at LIMIT 1", UUID.class);
        return jdbc.queryForObject(
                "INSERT INTO " + SCHEMA + ".deals (tenant_id, pipeline_id, stage_id, contact_id, branch_id, title, channel, product) "
                        + "VALUES (?, ?, ?, ?, ?, 'Test lead', 'WHATSAPP', ?) RETURNING id",
                UUID.class, TENANT, pipeline, stage, contact, branch, product);
    }

    private void owns(UUID dealId, UUID user) {
        jdbc.update("UPDATE " + SCHEMA + ".deals SET assigned_to = ? WHERE id = ?", user, dealId);
    }

    private RoutingResult route(UUID dealId, Instant at) {
        return TenantContext.callAs(TENANT, () -> engine.route(dealId, Set.of(), "NEW", at));
    }

    private UUID ownerOf(UUID dealId) {
        return jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, dealId);
    }

    private List<RepLoad> pool(Instant at) {
        return TenantContext.callAs(TENANT, () -> loads.snapshot(at, null));
    }

    private void addNewRep(String name, String email, Boolean keepTakingLeads) {
        TenantContext.runAs(TENANT, () -> users.addUser(adminRef, name, email, null, "REP", 30, 8, "1.00", null, null, keepTakingLeads));
    }

    private UUID userByEmail(String email) {
        return jdbc.queryForObject("SELECT id FROM common.users WHERE email = ?", UUID.class, email);
    }

    private void rosterShift(UUID rep) {
        jdbc.update("INSERT INTO " + SCHEMA + ".rep_shift (tenant_id, user_id, day_of_week, start_time, end_time) VALUES (?, ?, 1, '10:00', '19:00')",
                TENANT, rep);
    }

    /* ---- tests ---- */

    @Test
    void aNewLeadGoesToTheAdminEvenWhenClosedOrOnSunday() {
        UUID night = newLead("en", null);
        RoutingResult atNight = route(night, MON_21);
        assertThat(atNight.owner()).isEqualTo(admin);
        assertThat(atNight.isQueued()).isFalse();
        assertThat(ownerOf(night)).isEqualTo(admin);

        UUID sunday = newLead("en", null);
        assertThat(route(sunday, SUN_11).owner()).isEqualTo(admin);
        assertThat(ownerOf(sunday)).isEqualTo(admin);
        // The 5 minutes run from now, as for a rep: the reminder is there
        assertThat(jdbc.queryForObject("SELECT sla_due_at IS NOT NULL FROM " + SCHEMA + ".lead_routing WHERE deal_id = ?", Boolean.class, sunday))
                .isTrue();
    }

    @Test
    void noLimitsApplyToTheAdmin() {
        for (int i = 0; i < 31; i++) {
            owns(newLead(null, null), admin);
        }
        // Over the open-lead limit of a rep (30), and more than 8 new ones in the hour: all still go to the admin
        for (int i = 0; i < 12; i++) {
            assertThat(route(newLead(null, null), MON_11).owner()).isEqualTo(admin);
        }
        RepLoad only = pool(MON_21).get(0);
        assertThat(only.userId()).isEqualTo(admin);
        assertThat(only.limited()).isFalse();
        assertThat(only.underCapacity()).isTrue();
        assertThat(only.underHourlyCap()).isTrue();
    }

    @Test
    void theAdminIsTheOnlyEntryOfThePoolWhateverTheHour() {
        List<RepLoad> pool = pool(MON_21);
        assertThat(pool).extracting(RepLoad::userId).containsExactly(admin);
        assertThat(pool.get(0).inShift()).isTrue();
    }

    @Test
    void aLateLeadStaysWithTheAdmin_withNoAlert_andIsNotTakenAwayWhenARepJoins() {
        UUID lead = newLead("en", null);
        route(lead, MON_11);
        Instant late = MON_11.plusSeconds(6 * 60);
        TenantContext.runAs(TENANT, () -> tick.tickTenant(late));

        assertThat(ownerOf(lead)).isEqualTo(admin);
        assertThat(jdbc.queryForObject("SELECT escalated FROM " + SCHEMA + ".lead_routing WHERE deal_id = ?", Boolean.class, lead)).isTrue();
        assertThat(jdbc.queryForObject("SELECT sla_due_at IS NULL FROM " + SCHEMA + ".lead_routing WHERE deal_id = ?", Boolean.class, lead)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".alert WHERE deal_id = ?", Integer.class, lead)).isZero();
        assertThat(jdbc.queryForObject("SELECT reroute_count FROM " + SCHEMA + ".lead_routing WHERE deal_id = ?", Integer.class, lead)).isZero();

        // A rep joins later and is on shift: the late lead is not taken away
        addNewRep("New Rep", "new-solo-rep-late@acme.example.test", true);
        UUID rep = userByEmail("new-solo-rep-late@acme.example.test");
        rosterShift(rep);
        TenantContext.runAs(TENANT, () -> presence.setStatus(rep, "ONLINE", MON_11));
        TenantContext.runAs(TENANT, () -> tick.tickTenant(late.plusSeconds(3 * 60 * 60)));
        assertThat(ownerOf(lead)).isEqualTo(admin);
    }

    @Test
    void queuedLeadsAreGivenToTheAdminAndAnsweredOnesKeepNoClock() {
        UUID open = newLead(null, null);
        UUID answered = newLead(null, null);
        for (UUID lead : List.of(open, answered)) {
            jdbc.update("INSERT INTO " + SCHEMA + ".lead_routing (deal_id, tenant_id, queued_at) VALUES (?, ?, ?)",
                    lead, TENANT, Timestamp.from(MON_11.minusSeconds(20 * 60)));
        }
        jdbc.update("UPDATE " + SCHEMA + ".deals SET first_response_at = ? WHERE id = ?", Timestamp.from(MON_11), answered);

        int assigned = TenantContext.callAs(TENANT, () -> drain.drain(MON_21));
        assertThat(assigned).isEqualTo(2);
        assertThat(ownerOf(open)).isEqualTo(admin);
        assertThat(ownerOf(answered)).isEqualTo(admin);
        assertThat(jdbc.queryForObject("SELECT queued_at IS NULL FROM " + SCHEMA + ".lead_routing WHERE deal_id = ?", Boolean.class, open)).isTrue();
        assertThat(jdbc.queryForObject("SELECT sla_due_at FROM " + SCHEMA + ".lead_routing WHERE deal_id = ?", Timestamp.class, answered))
                .isNull();
    }

    @Test
    void theAiRepliesWaitOnlyInsideBusinessHours() {
        assertThat(TenantContext.callAs(TENANT, () -> loads.inShift(admin, MON_11))).isTrue();
        assertThat(TenantContext.callAs(TENANT, () -> loads.inShift(admin, MON_21))).isFalse();
        assertThat(TenantContext.callAs(TENANT, () -> loads.inShift(admin, SUN_11))).isFalse();
    }

    @Test
    void assigningByHandToTheAdminIsAllowed() {
        UUID lead = newLead(null, null);
        TenantContext.runAs(TENANT, () -> assigns.reassign(adminRef, lead, admin, "mine", MON_11));
        assertThat(ownerOf(lead)).isEqualTo(admin);
    }

    @Test
    void theAdminAppearsInTheAssigneesAndTheLoadList() {
        List<Map<String, Object>> assignees = TenantContext.callAs(TENANT, () -> board.assignees(MON_11));
        assertThat(assignees).anyMatch(row -> "ADMIN".equals(row.get("role")) && admin.equals(row.get("userId")));

        Map<String, Object> report = TenantContext.callAs(TENANT, () -> kpis.kpis(adminRef, MON_11.minusSeconds(3600), MON_11));
        assertThat(report.get("load").toString()).contains(adminName);
    }

    @Test
    void theAdminsOwnFieldsSayTheyAreSoloAndUnlimited() {
        Map<String, Object> me = TenantContext.callAs(TENANT, () -> presence.me(admin, MON_11));
        assertThat(me.get("solo")).isEqualTo(true);
        assertThat(me.get("takesLeads")).isEqualTo(true);
        assertThat(me.get("limited")).isEqualTo(false);
        assertThat(me.get("status")).isNull();
    }

    @Test
    void aRepCannotTurnTheLeadSwitchOn() {
        addNewRep("New Rep", "new-solo-rep-caller@acme.example.test", false);
        UserRef rep = new UserRef(userByEmail("new-solo-rep-caller@acme.example.test"), "REP");
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> {
            presence.setLeadSwitch(rep, true, MON_11);
            return null;
        })).isInstanceOf(ApiException.class);
    }

    @Test
    void theFirstRepWithTheAdminKeepingLeadsGoesToTheRepAndTheAdmin() {
        addNewRep("New Rep", "new-solo-rep1@acme.example.test", true);
        assertThat(takersOn()).containsExactly(admin);
        assertThat(TenantContext.callAs(TENANT, () -> takers.soloAdmin())).isEmpty();
        // The rep has no shift yet and is offline, so the admin (online, in hours) is the one in the pool
        TenantContext.runAs(TENANT, () -> presence.setStatus(admin, "ONLINE", MON_11));
        assertThat(pool(MON_11)).extracting(RepLoad::userId).containsExactly(admin);
    }

    @Test
    void theFirstRepWithOnlyTheRepKeepsTheLeadsAway_theAdminIsOutOfThePool() {
        addNewRep("New Rep", "new-solo-rep2@acme.example.test", false);
        UUID rep = userByEmail("new-solo-rep2@acme.example.test");
        assertThat(takersOn()).isEmpty();
        rosterShift(rep);
        TenantContext.runAs(TENANT, () -> presence.setStatus(rep, "ONLINE", MON_11));
        assertThat(route(newLead(null, null), MON_11).owner()).isEqualTo(rep);
    }

    @Test
    void lastRepDeactivatedBringsEverythingBackToTheAdmin() {
        addNewRep("New Rep", "new-solo-rep3@acme.example.test", false);
        UUID rep = userByEmail("new-solo-rep3@acme.example.test");
        TenantContext.runAs(TENANT, () -> users.setActive(adminRef, rep, false));
        assertThat(TenantContext.callAs(TENANT, () -> takers.soloAdmin())).contains(admin);
        assertThat(route(newLead(null, null), MON_11).owner()).isEqualTo(admin);
    }

    @Test
    void aRepWithOpenLeadsCanBeDeactivatedOnlyWhenTheLeadsMoveToTheAdmin() {
        addNewRep("New Rep", "new-solo-rep4@acme.example.test", false);
        UUID rep = userByEmail("new-solo-rep4@acme.example.test");
        UUID lead = newLead(null, null);
        owns(lead, rep);

        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> users.setActive(adminRef, rep, false)))
                .isInstanceOf(ApiException.class);
        assertThat(jdbc.queryForObject("SELECT active FROM common.users WHERE id = ?", Boolean.class, rep)).isTrue();

        TenantContext.runAs(TENANT, () -> users.setActive(adminRef, rep, false, true));
        assertThat(jdbc.queryForObject("SELECT active FROM common.users WHERE id = ?", Boolean.class, rep)).isFalse();
        assertThat(ownerOf(lead)).isEqualTo(admin);
    }

    @Test
    void aSecondAdminLeavesTheFirstWithEveryLead() {
        TenantContext.runAs(TENANT, () -> users.addUser(adminRef, "New Admin", "new-solo-admin2@acme.example.test", null,
                "ADMIN", 30, 8, "1.00", null, null, null));
        UUID second = userByEmail("new-solo-admin2@acme.example.test");
        assertThat(takersOn()).containsExactly(admin);
        assertThat(TenantContext.callAs(TENANT, () -> takers.soloAdmin())).contains(admin);
        assertThat(TenantContext.callAs(TENANT, () -> takers.takesLeads(second))).isFalse();
    }

    @Test
    void theSoloAdminCannotTurnTheSwitchOffWhileNobodyElseTakesLeads() {
        TenantContext.runAs(TENANT, () -> presence.setLeadSwitch(adminRef, true, MON_11));
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> {
            presence.setLeadSwitch(adminRef, false, MON_11);
            return null;
        })).isInstanceOf(ApiException.class);
    }

    /** The admins who take leads by their switch */
    private List<UUID> takersOn() {
        return TenantContext.callAs(TENANT, () -> takers.switchedOn());
    }
}
