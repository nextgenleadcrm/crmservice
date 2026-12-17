package com.kvs.crm.routing;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.routing.service.RoutingResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

/** The routing engine against the real wacrm_test database: the table cases that need stored history, and the concurrency check */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class RoutingEngineIT {

    static final Instant MON_11 = TestClockConfig.MONDAY_11_IST;      // Mon 11:00 IST, all reps in shift
    static final Instant MON_21 = Instant.parse("2026-12-07T15:30:00Z"); // Mon 21:00 IST, nobody in shift

    @Autowired RoutingEngine engine;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void resetRouting() {
        cleanLeads(jdbc);
    }

    private RoutingResult route(UUID dealId, Set<UUID> exclude, String reason, Instant at) {
        return TenantContext.callAs(TENANT, () -> engine.route(dealId, exclude, reason, at));
    }

    private UUID ownerOf(UUID dealId) {
        return jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, dealId);
    }

    @Test
    void case1_lowestLoadWins() {
        setRep(jdbc, RAVI, "ONLINE", 30, "1.00");
        setRep(jdbc, MEENA, "ONLINE", 30, "1.00");
        setRep(jdbc, KIRAN, "ONLINE", 30, "0.50");   // capacity 15
        setRep(jdbc, DIVYA, "ONLINE", 30, "1.00");
        load(jdbc, RAVI, 10);
        load(jdbc, MEENA, 5);
        load(jdbc, KIRAN, 5);
        load(jdbc, DIVYA, 20);

        UUID lead = newLead(jdbc, null, null);
        RoutingResult result = route(lead, Set.of(), "NEW", MON_11);

        assertThat(result.owner()).isEqualTo(MEENA);
        assertThat(result.reason()).isEqualTo("NEW");
        assertThat(ownerOf(lead)).isEqualTo(MEENA);
        assertThat(jdbc.queryForObject("SELECT sla_due_at FROM " + SCHEMA + ".lead_routing WHERE deal_id = ?", Timestamp.class, lead).toInstant())
                .isEqualTo(MON_11.plus(Duration.ofMinutes(5)));
    }

    @Test
    void case2_tieGoesToTheRepNeverAssigned() {
        jdbc.update("UPDATE " + SCHEMA + ".rep_profile SET last_assigned_at = ? WHERE user_id = ?",
                Timestamp.from(MON_11.minus(Duration.ofHours(1))), RAVI);
        UUID lead = newLead(jdbc, null, null);
        assertThat(route(lead, Set.of(), "NEW", MON_11).owner()).isEqualTo(MEENA);
    }

    @Test
    void case3_stickyOwnerWinsEvenWhenBusiest() {
        UUID contact = contact(jdbc, nextPhone(), null);
        closedLead(jdbc, contact, DIVYA);
        pastAssignment(jdbc, closedDealOf(contact), DIVYA, "NEW", MON_11.minus(Duration.ofDays(10)));
        load(jdbc, DIVYA, 20);    // highest load, still sticky

        UUID lead = lead(jdbc, contact, null);
        RoutingResult result = route(lead, Set.of(), "NEW", MON_11);

        assertThat(result.owner()).isEqualTo(DIVYA);
        assertThat(result.reason()).isEqualTo("STICKY");
    }

    @Test
    void case4_stickyOwnerOnBreakIsSkipped() {
        UUID contact = contact(jdbc, nextPhone(), null);
        closedLead(jdbc, contact, DIVYA);
        pastAssignment(jdbc, closedDealOf(contact), DIVYA, "NEW", MON_11.minus(Duration.ofDays(10)));
        load(jdbc, DIVYA, 20);
        setRep(jdbc, DIVYA, "BREAK", 30, "1.00");

        UUID lead = lead(jdbc, contact, null);
        RoutingResult result = route(lead, Set.of(), "NEW", MON_11);

        assertThat(result.owner()).isNotEqualTo(DIVYA);
        assertThat(result.reason()).isEqualTo("NEW");
    }

    @Test
    void case5_stickyWindowIsThirtyDays() {
        UUID contact = contact(jdbc, nextPhone(), null);
        closedLead(jdbc, contact, DIVYA);
        pastAssignment(jdbc, closedDealOf(contact), DIVYA, "NEW", MON_11.minus(Duration.ofDays(45)));
        load(jdbc, DIVYA, 20);

        UUID lead = lead(jdbc, contact, null);
        RoutingResult result = route(lead, Set.of(), "NEW", MON_11);

        assertThat(result.owner()).isNotEqualTo(DIVYA);
        assertThat(result.reason()).isEqualTo("NEW");
    }

    /**
     * A rep_profile row left in this schema for a user who now belongs to another tenant (seen in the local wacrm data,
     * 17 Dec 2026) must never put that user in this tenant's pool, however idle and online they are.
     */
    @Test
    void case8b_aUserOfAnotherTenantIsNeverInThePool() {
        setAllReps(jdbc, "OFFLINE", 30, 8, "1.00");
        UUID outsider = jdbc.queryForObject("INSERT INTO common.users (tenant_id, name, email, password_hash, role) "
                + "VALUES ('othertenant', 'Other Rep', 'new-routing-outsider@other.example.test', 'not-a-real-hash', 'REP') "
                + "RETURNING id", UUID.class);
        try {
            jdbc.update("INSERT INTO " + SCHEMA + ".rep_profile (user_id, tenant_id, status) VALUES (?, ?, 'ONLINE')", outsider, TENANT);
            jdbc.update("INSERT INTO " + SCHEMA + ".user_branch (user_id, branch_id, tenant_id) VALUES (?, ?, ?)",
                    outsider, MAIN_BRANCH, TENANT);
            jdbc.update("INSERT INTO " + SCHEMA + ".rep_shift (tenant_id, user_id, day_of_week, start_time, end_time) "
                    + "VALUES (?, ?, 1, '00:00', '23:59')", TENANT, outsider);
            UUID lead = newLead(jdbc, null, null);

            RoutingResult result = route(lead, Set.of(), "NEW", MON_11);

            assertThat(result.isQueued()).isTrue();
            assertThat(ownerOf(lead)).isNull();
        } finally {
            jdbc.update("DELETE FROM " + SCHEMA + ".rep_shift WHERE user_id = ?", outsider);
            jdbc.update("DELETE FROM " + SCHEMA + ".user_branch WHERE user_id = ?", outsider);
            jdbc.update("DELETE FROM " + SCHEMA + ".rep_profile WHERE user_id = ?", outsider);
            jdbc.update("DELETE FROM common.users WHERE id = ?", outsider);
        }
    }

    @Test
    void case8_allRepsOfflineQueuesTheLead() {
        setAllReps(jdbc, "OFFLINE", 30, 8, "1.00");
        UUID lead = newLead(jdbc, null, null);

        RoutingResult result = route(lead, Set.of(), "NEW", MON_11);

        assertThat(result.isQueued()).isTrue();
        assertThat(result.reason()).isEqualTo("QUEUED");
        assertThat(ownerOf(lead)).isNull();
        assertThat(jdbc.queryForObject("SELECT queued_at IS NOT NULL FROM " + SCHEMA + ".lead_routing WHERE deal_id = ?", Boolean.class, lead))
                .isTrue();
    }

    @Test
    void case9_hourlyCapSkipsTheRepEvenWithLowestLoad() {
        // Meena has 8 new leads in the last hour, which is her cap, and she has the lowest load
        for (int i = 0; i < 8; i++) {
            UUID closed = closedLead(jdbc, contact(jdbc, nextPhone(), null), null);
            pastAssignment(jdbc, closed, MEENA, "NEW", MON_11.minus(Duration.ofMinutes(10)));
        }
        load(jdbc, RAVI, 5);
        load(jdbc, KIRAN, 5);
        load(jdbc, DIVYA, 5);

        UUID lead = newLead(jdbc, null, null);
        assertThat(route(lead, Set.of(), "NEW", MON_11).owner()).isEqualTo(RAVI);
    }

    @Test
    void case14_arrivalOutsideShiftIsQueuedWithNextOpeningDeadline() {
        UUID lead = newLead(jdbc, null, null);

        RoutingResult result = route(lead, Set.of(), "NEW", MON_21);

        assertThat(result.isQueued()).isTrue();
        assertThat(jdbc.queryForObject("SELECT sla_due_at FROM " + SCHEMA + ".lead_routing WHERE deal_id = ?", Timestamp.class, lead).toInstant())
                .isEqualTo(Instant.parse("2026-12-08T04:35:00Z")); // Tue 10:05 IST
    }

    @Test
    void case15_fiftyConcurrentRoutingsNeverOverfillAnyRep() throws Exception {
        setAllReps(jdbc, "ONLINE", 10, 100, "1.00");   // capacity 10 each: 4 reps hold 40 leads
        List<UUID> leads = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            leads.add(newLead(jdbc, null, null));
        }

        ExecutorService pool = Executors.newFixedThreadPool(20);
        try {
            List<Future<RoutingResult>> futures = new ArrayList<>();
            for (UUID lead : leads) {
                Callable<RoutingResult> task = () -> route(lead, Set.of(), "NEW", MON_11);
                futures.add(pool.submit(task));
            }
            int assigned = 0;
            int queued = 0;
            for (Future<RoutingResult> f : futures) {
                if (f.get().isQueued()) {
                    queued++;
                } else {
                    assigned++;
                }
            }
            assertThat(assigned).isEqualTo(40);
            assertThat(queued).isEqualTo(10);
        } finally {
            pool.shutdown();
        }

        for (UUID rep : List.of(RAVI, MEENA, KIRAN, DIVYA)) {
            Integer active = jdbc.queryForObject(
                    "SELECT count(*) FROM " + SCHEMA + ".deals WHERE assigned_to = ? AND status = 'open'", Integer.class, rep);
            assertThat(active).as("active leads for %s", rep).isEqualTo(10);
        }
    }

    /** The deal of a contact's closed lead, for an assignment that refers to it */
    private UUID closedDealOf(UUID contact) {
        return jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".deals WHERE contact_id = ? AND status = 'won'", UUID.class, contact);
    }
}
