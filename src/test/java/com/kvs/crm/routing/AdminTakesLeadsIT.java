package com.kvs.crm.routing;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.LoadCalculator;
import com.kvs.crm.routing.service.PresenceService;
import com.kvs.crm.routing.service.RepLoad;
import com.kvs.crm.routing.service.RoutingEngine;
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
 * The admin who takes leads beside reps (docs/plans/43-single-admin.md, "With the switch on, beside reps"), on the tenant Shobha
 * Developer (schema shobhadata). Reps are added for each test and removed after it; the admin's switch is put back to off.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class AdminTakesLeadsIT {

    static final String TENANT = "b55099ad-6276-40cb-9afb-d6fe7d0f67a6";   // Shobha Developer
    static final String SCHEMA = "shobhadata";
    static final Instant MON_11 = TestClockConfig.MONDAY_11_IST;        // Mon 11:00 IST: open
    static final Instant MON_21 = Instant.parse("2026-12-07T15:30:00Z"); // Mon 21:00 IST: closed

    @Autowired RoutingEngine engine;
    @Autowired LoadCalculator loads;
    @Autowired PresenceService presence;
    @Autowired UserAdminService users;
    @Autowired TeamBoard board;
    @Autowired JdbcTemplate jdbc;

    UUID admin;
    UserRef adminRef;
    private boolean adminHadProfile;

    @BeforeEach
    void setUp() {
        cleanAll();
        admin = jdbc.queryForObject("SELECT id FROM common.users WHERE tenant_id = ? AND role = 'ADMIN' AND active", UUID.class, TENANT);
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
        String ids = "(SELECT id FROM common.users WHERE email LIKE 'new-beside-%@acme.example.test')";
        jdbc.update("DELETE FROM " + SCHEMA + ".user_audit WHERE target_id IN " + ids + " OR actor_id IN " + ids);
        jdbc.update("DELETE FROM " + SCHEMA + ".rep_shift WHERE user_id IN " + ids);
        jdbc.update("DELETE FROM " + SCHEMA + ".rep_number WHERE user_id IN " + ids);
        jdbc.update("DELETE FROM " + SCHEMA + ".user_branch WHERE user_id IN " + ids);
        jdbc.update("DELETE FROM " + SCHEMA + ".rep_profile WHERE user_id IN " + ids);
        jdbc.update("DELETE FROM common.users WHERE email LIKE 'new-beside-%@acme.example.test'");
    }

    /** A rep who is on shift on Monday 10:00-19:00 and ONLINE, with the given caps */
    private UUID onlineRep(String tag, int maxActive) {
        String email = "new-beside-" + tag + "@acme.example.test";
        TenantContext.runAs(TENANT, () -> users.addUser(adminRef, "Rep " + tag, email, null, "REP", maxActive, 8, "1.00", null, null, false));
        UUID rep = jdbc.queryForObject("SELECT id FROM common.users WHERE email = ?", UUID.class, email);
        jdbc.update("INSERT INTO " + SCHEMA + ".rep_shift (tenant_id, user_id, day_of_week, start_time, end_time) VALUES (?, ?, 1, '10:00', '19:00')",
                TENANT, rep);
        TenantContext.runAs(TENANT, () -> presence.setStatus(rep, "ONLINE", MON_11));
        return rep;
    }

    private UUID newLead() {
        UUID contact = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".contacts (tenant_id, phone, name, language) VALUES (?, ?, ?, NULL) RETURNING id",
                UUID.class, TENANT, nextPhone(), "Test lead");
        UUID pipeline = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".pipelines WHERE code = 'LEADS'", UUID.class);
        UUID stage = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".pipeline_stages WHERE pipeline_id = ? AND code = 'NEW'", UUID.class, pipeline);
        UUID branch = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".branch ORDER BY created_at LIMIT 1", UUID.class);
        return jdbc.queryForObject(
                "INSERT INTO " + SCHEMA + ".deals (tenant_id, pipeline_id, stage_id, contact_id, branch_id, title, channel) "
                        + "VALUES (?, ?, ?, ?, ?, 'Test lead', 'WHATSAPP') RETURNING id",
                UUID.class, TENANT, pipeline, stage, contact, branch);
    }

    private void owns(UUID dealId, UUID user) {
        jdbc.update("UPDATE " + SCHEMA + ".deals SET assigned_to = ? WHERE id = ?", user, dealId);
    }

    private UUID ownerOf(UUID dealId) {
        return jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, dealId);
    }

    private List<RepLoad> pool(Instant at) {
        return TenantContext.callAs(TENANT, () -> loads.snapshot(at, null));
    }

    private UUID route(UUID dealId, Instant at) {
        return TenantContext.callAs(TENANT, () -> engine.route(dealId, Set.of(), "NEW", at)).owner();
    }

    @Test
    void theSwitchPutsTheAdminInThePoolBesideTheRepsDuringBusinessHours() {
        UUID rep = onlineRep("a", 30);
        TenantContext.runAs(TENANT, () -> presence.setLeadSwitch(adminRef, true, MON_11));
        TenantContext.runAs(TENANT, () -> presence.setStatus(admin, "ONLINE", MON_11));

        RepLoad adminLoad = pool(MON_11).stream().filter(r -> r.userId().equals(admin)).findFirst().orElseThrow();
        assertThat(adminLoad.limited()).isFalse();
        assertThat(adminLoad.inShift()).isTrue();
        assertThat(pool(MON_11)).extracting(RepLoad::userId).contains(rep);

        // After closing time neither is in shift, so neither can be picked (RoutingPolicy skips people out of shift)
        assertThat(pool(MON_21)).filteredOn(r -> r.userId().equals(admin) || r.userId().equals(rep))
                .allSatisfy(r -> assertThat(r.inShift()).isFalse());
    }

    @Test
    void anOfflineAdminIsNotInThePool() {
        onlineRep("b", 30);
        TenantContext.runAs(TENANT, () -> presence.setLeadSwitch(adminRef, true, MON_11));
        assertThat(pool(MON_11)).extracting(RepLoad::userId).doesNotContain(admin);
    }

    @Test
    void anAdminWithoutTheSwitchNeverGetsALeadWhileRepsExist_evenWithAnOldProfileRow() {
        UUID rep = onlineRep("c", 30);
        jdbc.update("INSERT INTO " + SCHEMA + ".rep_profile (user_id, tenant_id, status) VALUES (?, ?, 'ONLINE') "
                + "ON CONFLICT (user_id) DO UPDATE SET status = 'ONLINE', admin_takes_leads = false", admin, TENANT);
        assertThat(pool(MON_11)).extracting(RepLoad::userId).containsExactly(rep);
        assertThat(route(newLead(), MON_11)).isEqualTo(rep);
    }

    @Test
    void theAdminTakesALeadOnlyWhenTheRepsAreFull_orWhenTheyHaveMoreLoad() {
        UUID rep = onlineRep("d", 1);
        TenantContext.runAs(TENANT, () -> presence.setLeadSwitch(adminRef, true, MON_11));
        TenantContext.runAs(TENANT, () -> presence.setStatus(admin, "ONLINE", MON_11));
        // The admin has 40 open leads, over any limit of a rep, but the rep has none: the rep gets the next lead
        for (int i = 0; i < 40; i++) {
            owns(newLead(), admin);
        }
        assertThat(route(newLead(), MON_11)).isEqualTo(rep);

        // The rep is now full (1 of 1): the admin, unlimited, gets the lead
        owns(newLead(), rep);
        assertThat(route(newLead(), MON_11)).isEqualTo(admin);
    }

    @Test
    void theTeamAndTheAssigneesShowTheAdminWhileTheSwitchIsOn() {
        onlineRep("e", 30);
        TenantContext.runAs(TENANT, () -> presence.setLeadSwitch(adminRef, true, MON_11));
        List<Map<String, Object>> assignees = TenantContext.callAs(TENANT, () -> board.assignees(MON_11));
        assertThat(assignees).anyMatch(row -> "ADMIN".equals(row.get("role")) && admin.equals(row.get("userId")));

        Map<String, Object> me = TenantContext.callAs(TENANT, () -> presence.me(admin, MON_11));
        assertThat(me.get("takesLeads")).isEqualTo(true);
        assertThat(me.get("solo")).isEqualTo(false);
        assertThat(me.get("limited")).isEqualTo(false);
        assertThat(me.get("status")).isNotNull();
    }

    @Test
    void turningTheSwitchOffKeepsTheLeadsTheAdminHasAndIsAllowedWhileAnotherRepTakesLeads() {
        onlineRep("f", 30);
        TenantContext.runAs(TENANT, () -> presence.setLeadSwitch(adminRef, true, MON_11));
        UUID kept = newLead();
        owns(kept, admin);
        TenantContext.runAs(TENANT, () -> presence.setLeadSwitch(adminRef, false, MON_11));
        assertThat(ownerOf(kept)).isEqualTo(admin);
        assertThat(pool(MON_11)).extracting(RepLoad::userId).doesNotContain(admin);
    }

    @Test
    void onlyAnAdminCanChangeTheSwitch() {
        UUID rep = onlineRep("g", 30);
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> {
            presence.setLeadSwitch(new UserRef(rep, "REP"), true, MON_11);
            return null;
        })).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> {
            presence.setLeadSwitch(new UserRef(UUID.randomUUID(), "MANAGER"), true, MON_11);
            return null;
        })).isInstanceOf(ApiException.class);
    }
}
