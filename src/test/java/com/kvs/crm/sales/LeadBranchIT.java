package com.kvs.crm.sales;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.sales.service.LeadBranch;
import com.kvs.crm.sales.service.LeadMoveService;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Numbers belong to the tenant, so a message's branch comes from the customer (docs/plans/10-multiple-numbers.md):
 * the branch of their open lead, else the tenant's first active branch.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class LeadBranchIT {

    @Autowired LeadBranch leadBranch;
    @Autowired LeadMoveService moves;
    @Autowired JdbcTemplate jdbc;

    private UUID second;

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".user_branch WHERE branch_id IN (SELECT id FROM " + SCHEMA + ".branch WHERE code = 'TEST-SECOND')");
        jdbc.update("DELETE FROM " + SCHEMA + ".branch WHERE code = 'TEST-SECOND'");
        second = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".branch (tenant_id, code, name) VALUES (?, 'TEST-SECOND', 'Second') RETURNING id",
                UUID.class, TENANT);
    }

    @AfterEach
    void tearDown() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".doctor WHERE name = 'TEST move doctor'");
        jdbc.update("DELETE FROM " + SCHEMA + ".user_branch WHERE branch_id IN (SELECT id FROM " + SCHEMA + ".branch WHERE code = 'TEST-SECOND')");
        jdbc.update("DELETE FROM " + SCHEMA + ".branch WHERE code = 'TEST-SECOND'");
    }

    @Test
    void aMovedLeadLosesADoctorWhoDoesNotWorkAtTheNewBranch() {
        UUID doctor = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".doctor (tenant_id, name, speciality, languages, slot_minutes, fee, active, branch_id) "
                + "VALUES (?, 'TEST move doctor', 'Move test', '{en}', 15, 500.00, true, ?) RETURNING id", UUID.class, TENANT, MAIN_BRANCH);
        UUID lead = newLead(jdbc, null, null);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET doctor_id = ? WHERE id = ?", doctor, lead);

        TenantContext.runAs(TENANT, () -> moves.moveToBranch(MANAGER_USER, lead, second, TestClockConfig.MONDAY_11_IST));

        assertThat(branchOf(lead)).isEqualTo(second);
        assertThat(jdbc.queryForObject("SELECT doctor_id FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, lead)).isNull();
    }

    @Test
    void aNewCustomerGoesToTheFirstBranch() {
        UUID contact = contact(jdbc, nextPhone(), null);

        assertThat(TenantContext.callAs(TENANT, () -> leadBranch.forContact(contact))).isEqualTo(MAIN_BRANCH);
    }

    @Test
    void aReturningCustomerStaysWithTheBranchOfTheirOpenLead() {
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID lead = lead(jdbc, contact, null);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET branch_id = ? WHERE id = ?", second, lead);

        assertThat(TenantContext.callAs(TENANT, () -> leadBranch.forContact(contact))).isEqualTo(second);
    }

    @Test
    void aClosedLeadDoesNotHoldTheCustomerInItsBranch() {
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID lead = lead(jdbc, contact, null);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET branch_id = ?, status = 'won', closed_at = now() WHERE id = ?", second, lead);

        assertThat(TenantContext.callAs(TENANT, () -> leadBranch.forContact(contact))).isEqualTo(MAIN_BRANCH);
    }

    // ---- a rep or manager moves a lead (PUT /leads/{id}/branch) ----

    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");
    static final UserRef REP_RAVI = new UserRef(RAVI, "REP");

    private UUID ownerOf(UUID lead) {
        return jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, lead);
    }

    private UUID branchOf(UUID lead) {
        return jdbc.queryForObject("SELECT branch_id FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, lead);
    }

    @Test
    void aMovedLeadKeepsAnOwnerWhoDoesNotWorkAtTheNewBranch() {
        UUID lead = newLead(jdbc, null, null);
        owns(jdbc, lead, RAVI);

        TenantContext.runAs(TENANT, () -> moves.moveToBranch(MANAGER_USER, lead, second, TestClockConfig.MONDAY_11_IST));

        assertThat(branchOf(lead)).isEqualTo(second);
        // The number picks the rep, not the branch (docs/plans/35-number-routing.md)
        assertThat(ownerOf(lead)).isEqualTo(RAVI);
    }

    @Test
    void aRepMovesTheirOwnLeadAndKeepsIt() {
        UUID lead = newLead(jdbc, null, null);
        owns(jdbc, lead, RAVI);

        TenantContext.runAs(TENANT, () -> moves.moveToBranch(REP_RAVI, lead, second, TestClockConfig.MONDAY_11_IST));

        assertThat(branchOf(lead)).isEqualTo(second);
        assertThat(ownerOf(lead)).isEqualTo(RAVI);
    }

    @Test
    void aClosedLeadOrTheSameBranchIsRefused() {
        UUID lead = newLead(jdbc, null, null);
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> moves.moveToBranch(MANAGER_USER, lead, MAIN_BRANCH, TestClockConfig.MONDAY_11_IST)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("same_branch");

        jdbc.update("UPDATE " + SCHEMA + ".deals SET status = 'won', closed_at = now() WHERE id = ?", lead);
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> moves.moveToBranch(MANAGER_USER, lead, second, TestClockConfig.MONDAY_11_IST)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("lead_closed");
    }
}
