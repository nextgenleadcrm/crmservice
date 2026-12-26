package com.kvs.crm.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.BranchService;
import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.exotel.ExotelDialService;
import com.kvs.crm.notification.WithFakeExpo;
import com.kvs.crm.routing.service.NumberTeam;
import com.kvs.crm.routing.service.QueueDrain;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.routing.service.RoutingResult;
import com.kvs.crm.sales.service.LeadMoveService;
import com.kvs.crm.sales.service.LeadQueryService;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A lead goes to the reps of the number it came in on, not to the reps of its branch (docs/plans/35-number-routing.md) */
class NumberRoutingIT extends WithFakeExpo {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;
    static final String SALES = "990000000000001";
    static final String CARE = "990000000000002";
    static final String EXOPHONE = "+912200000077";
    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");
    static final UserRef REP_RAVI = new UserRef(RAVI, "REP");

    @Autowired RoutingEngine engine;
    @Autowired QueueDrain drain;
    @Autowired NumberTeam numbers;
    @Autowired UserAdminService users;
    @Autowired LeadMoveService moves;
    @Autowired LeadQueryService queries;
    @Autowired BranchService branches;
    @Autowired ExotelDialService dial;
    @Autowired AuthService auth;

    private UUID second;

    @BeforeEach
    void setUp() {
        clean();
        tenantNumber(jdbc, SALES, false);
        tenantNumber(jdbc, CARE, false);
        jdbc.update("INSERT INTO " + SCHEMA + ".exotel_config (exophone, label, updated_by) VALUES (?, 'Front desk', ?)", EXOPHONE, MANAGER);
        second = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".branch (tenant_id, code, name) VALUES (?, 'TEST-SECOND', 'Second') RETURNING id",
                UUID.class, TENANT);
    }

    @AfterEach
    void clean() {
        cleanLeads(jdbc);
        jdbc.update("UPDATE common.users SET active = true WHERE id IN (?, ?, ?, ?)", RAVI, MEENA, KIRAN, DIVYA);
        jdbc.update("DELETE FROM " + SCHEMA + ".rep_doctor WHERE doctor_id IN (SELECT id FROM " + SCHEMA + ".doctor WHERE name = 'TEST number doctor')");
        jdbc.update("DELETE FROM " + SCHEMA + ".doctor WHERE name = 'TEST number doctor'");
        jdbc.update("DELETE FROM " + SCHEMA + ".branch WHERE code = 'TEST-SECOND'");
        jdbc.update("DELETE FROM " + SCHEMA + ".exotel_config WHERE exophone = ?", EXOPHONE);
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_config WHERE phone_number_id IN (?, ?)", SALES, CARE);
        jdbc.update("DELETE FROM common.channel_number WHERE external_id IN (?, ?)", SALES, CARE);
    }

    private void answers(UUID rep, String... entryNumbers) {
        TenantContext.runAs(TENANT, () -> numbers.replace(rep, List.of(entryNumbers)));
    }

    private UUID leadOn(String entryNumber) {
        return on(newLead(jdbc, null, null), entryNumber);
    }

    private UUID on(UUID lead, String entryNumber) {
        jdbc.update("UPDATE " + SCHEMA + ".deals SET entry_number = ? WHERE id = ?", entryNumber, lead);
        return lead;
    }

    private void inBranch(UUID lead, UUID branch) {
        jdbc.update("UPDATE " + SCHEMA + ".deals SET branch_id = ? WHERE id = ?", branch, lead);
    }

    private RoutingResult route(UUID lead, Set<UUID> exclude, String reason) {
        return TenantContext.callAs(TENANT, () -> engine.route(lead, exclude, reason, NOW));
    }

    private UUID ownerOf(UUID lead) {
        return jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, lead);
    }

    private NumberTeam.Team team(String entryNumber) {
        return TenantContext.callAs(TENANT, () -> numbers.of(entryNumber));
    }

    // ---- who gets a lead ----

    @Test
    void aLeadGoesOnlyToARepOfItsNumberHoweverBusyAndWhateverItsBranch() {
        answers(DIVYA, SALES);
        load(jdbc, DIVYA, 20); // the others are idle

        UUID here = leadOn(SALES);
        UUID elsewhere = leadOn(SALES);
        inBranch(elsewhere, second); // nobody works at the second branch

        assertThat(route(here, Set.of(), "NEW").owner()).isEqualTo(DIVYA);
        assertThat(route(elsewhere, Set.of(), "NEW").owner()).isEqualTo(DIVYA);
    }

    @Test
    void twoNumbersOfOneBranchHaveTwoTeams() {
        answers(RAVI, SALES);
        answers(MEENA, CARE);

        assertThat(route(leadOn(SALES), Set.of(), "NEW").owner()).isEqualTo(RAVI);
        assertThat(route(leadOn(CARE), Set.of(), "NEW").owner()).isEqualTo(MEENA);
        assertThat(route(leadOn(SALES), Set.of(), "NEW").owner()).isEqualTo(RAVI);
    }

    @Test
    void aNumberNobodyWasChosenForIsOpenToEveryRep() {
        answers(RAVI, SALES);

        assertThat(team(CARE).openToAll()).isTrue();
        assertThat(team(null).openToAll()).isTrue();
        assertThat(team("990000000000009").openToAll()).as("a number removed from Settings").isTrue();
        assertThat(team(SALES).openToAll()).isFalse();
        // A rep with a number of their own still gets leads from an open one
        setAllReps(jdbc, "OFFLINE", 30, 8, "1.00");
        setRep(jdbc, RAVI, "ONLINE", 30, "1.00");
        assertThat(route(leadOn(CARE), Set.of(), "NEW").owner()).isEqualTo(RAVI);
    }

    @Test
    void aNumberWhoseLastRepIsDeactivatedOpensToEveryRep() {
        answers(RAVI, SALES);
        jdbc.update("UPDATE common.users SET active = false WHERE id = ?", RAVI);

        assertThat(team(SALES).openToAll()).isTrue();
        assertThat(route(leadOn(SALES), Set.of(), "NEW").owner()).isNotNull().isNotEqualTo(RAVI);
    }

    @Test
    void aRepWhoIsOnlyOfflineKeepsTheNumberAndTheLeadWaits() {
        answers(RAVI, SALES);
        setRep(jdbc, RAVI, "OFFLINE", 30, "1.00");

        assertThat(route(leadOn(SALES), Set.of(), "NEW").isQueued()).isTrue();
    }

    @Test
    void aReroutedLeadStaysInItsTeam() {
        answers(RAVI, SALES);
        answers(MEENA, SALES);
        UUID lead = leadOn(SALES);
        owns(jdbc, lead, RAVI);

        assertThat(route(lead, Set.of(RAVI), "SLA_REROUTE").owner()).isEqualTo(MEENA);
        assertThat(route(lead, Set.of(RAVI, MEENA), "SLA_REROUTE").isQueued()).isTrue();
    }

    @Test
    void aFullTeamDoesNotHoldBackTheQueueOfAnotherNumber() {
        answers(RAVI, SALES);
        answers(MEENA, CARE);
        setAllReps(jdbc, "OFFLINE", 30, 8, "1.00");
        UUID first = leadOn(SALES);
        UUID next = leadOn(CARE);
        route(first, Set.of(), "NEW");
        route(next, Set.of(), "NEW");
        setRep(jdbc, MEENA, "ONLINE", 30, "1.00");
        setRep(jdbc, KIRAN, "ONLINE", 30, "1.00"); // free, but answers neither

        TenantContext.callAs(TENANT, () -> drain.drain(NOW));

        assertThat(ownerOf(first)).isNull();
        assertThat(ownerOf(next)).isEqualTo(MEENA);
    }

    // ---- a returning customer, and a doctor's reps ----

    @Test
    void aReturningCustomerKeepsTheirRepAcrossBranchesWhileTheRepAnswersTheNumber() {
        answers(RAVI, SALES);
        answers(MEENA, SALES);
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID old = closedLead(jdbc, contact, RAVI);
        inBranch(old, second);
        pastAssignment(jdbc, old, RAVI, "NEW", NOW.minus(Duration.ofDays(10)));
        load(jdbc, RAVI, 10);

        RoutingResult again = route(on(lead(jdbc, contact, null), SALES), Set.of(), "NEW");
        assertThat(again.owner()).isEqualTo(RAVI);
        assertThat(again.reason()).isEqualTo("STICKY");
    }

    @Test
    void aPreviousRepWhoNoLongerAnswersTheNumberDoesNotGetTheCustomerBack() {
        answers(MEENA, SALES);
        answers(DIVYA, SALES);
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID older = closedLead(jdbc, contact, DIVYA);
        pastAssignment(jdbc, older, DIVYA, "NEW", NOW.minus(Duration.ofDays(20)));
        pastAssignment(jdbc, older, RAVI, "MANUAL", NOW.minus(Duration.ofDays(10)));
        load(jdbc, DIVYA, 10);

        // Not Ravi, the last one, but Divya: of the reps of this number, she knows the customer
        assertThat(route(on(lead(jdbc, contact, null), SALES), Set.of(), "NEW").owner()).isEqualTo(DIVYA);
    }

    @Test
    void theDoctorsRepComesFirstButOnlyInsideTheNumbersTeam() {
        answers(RAVI, SALES);
        answers(MEENA, SALES);
        UUID doctor = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".doctor (tenant_id, name, speciality, languages, slot_minutes, fee, active, branch_id) "
                + "VALUES (?, 'TEST number doctor', 'Number test', '{en}', 15, 500.00, true, ?) RETURNING id", UUID.class, TENANT, MAIN_BRANCH);
        for (UUID rep : List.of(MEENA, KIRAN)) {
            jdbc.update("INSERT INTO " + SCHEMA + ".rep_doctor (user_id, doctor_id, tenant_id) VALUES (?, ?, ?)", rep, doctor, TENANT);
        }
        load(jdbc, MEENA, 5); // busier than Ravi; Kiran is idle but does not answer this number
        UUID lead = leadOn(SALES);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET doctor_id = ? WHERE id = ?", doctor, lead);

        assertThat(route(lead, Set.of(), "NEW").owner()).isEqualTo(MEENA);
    }

    // ---- calls ----

    @Test
    void anExophoneIsKnownByItsLastTenDigits() {
        answers(MEENA, EXOPHONE);

        for (String form : List.of("+912200000077", "+02200000077", "+2200000077")) {
            assertThat(team(form).chosen()).as(form).containsExactly(MEENA);
        }
        assertThat(team("+912200000078").openToAll()).isTrue();
    }

    @Test
    void anExotelCallRingsOnlyTheNumbersReps() {
        answers(MEENA, EXOPHONE);
        answers(KIRAN, EXOPHONE);
        Map<UUID, String> phones = Map.of(RAVI, "+919990000071", MEENA, "+919990000072", KIRAN, "+919990000073", DIVYA, "+919990000074");
        Map<UUID, String> before = new java.util.HashMap<>();
        phones.forEach((rep, phone) -> {
            before.put(rep, jdbc.queryForObject("SELECT phone_e164 FROM common.users WHERE id = ?", String.class, rep));
            jdbc.update("UPDATE common.users SET phone_e164 = ? WHERE id = ?", phone, rep);
        });
        try {
            String list = TenantContext.callAs(TENANT, () -> dial.dialList(
                    Map.of("CallSid", "sid-number-1", "From", "+919811111177", "To", "02200000077"), NOW));

            assertThat(list.split(",")).containsExactlyInAnyOrder(phones.get(MEENA), phones.get(KIRAN));
        } finally {
            before.forEach((rep, phone) -> jdbc.update("UPDATE common.users SET phone_e164 = ? WHERE id = ?", phone, rep));
        }
    }

    // ---- what a rep and a manager see ----

    @Test
    void aRepSeesTheirLeadOfABranchTheyDoNotWorkAtAndAManagerStillSeesByBranch() {
        UUID lead = leadOn(SALES);
        inBranch(lead, second);
        owns(jdbc, lead, RAVI);
        String branch = second.toString();

        TenantContext.runAs(TENANT, () -> {
            assertThat(queries.list(REP_RAVI, "mine", null, null, 0, 20, NOW).total()).isEqualTo(1);
            assertThat(queries.list(REP_RAVI, "mine", null, null, branch, 0, 20, NOW).total()).isEqualTo(1);
            assertThat(branches.list(REP_RAVI)).extracting(BranchService.Branch::id).contains(branch, MAIN_BRANCH.toString());
            assertThat(branches.list(new UserRef(MEENA, "REP"))).extracting(BranchService.Branch::id).doesNotContain(branch);
            assertThatThrownBy(() -> queries.list(REP_RAVI, "all", null, null, 0, 20, NOW)).isInstanceOf(ApiException.class);

            assertThat(queries.list(MANAGER_USER, "all", null, null, 0, 20, NOW).total()).isZero();
            assertThatThrownBy(() -> queries.list(MANAGER_USER, "all", null, null, branch, 0, 20, NOW))
                    .isInstanceOf(ApiException.class).extracting("code").isEqualTo("branch_not_yours");
        });
    }

    @Test
    void movingALeadToAnotherBranchKeepsItsOwnerOrItsPlaceInTheQueue() {
        UUID owned = leadOn(SALES);
        owns(jdbc, owned, RAVI);
        UUID waiting = leadOn(SALES);

        TenantContext.runAs(TENANT, () -> {
            moves.moveToBranch(REP_RAVI, owned, second, NOW);
            moves.moveToBranch(MANAGER_USER, waiting, second, NOW);
        });

        assertThat(ownerOf(owned)).isEqualTo(RAVI);
        assertThat(ownerOf(waiting)).isNull();
    }

    // ---- choosing the numbers, over HTTP ----

    @Test
    void aManagerChoosesARepsNumbersAndEveryListShowsThem() {
        String token = auth.login("manager@acme.example.test", SEED_PASSWORD).accessToken();
        String path = "/api/v1/routing/reps/" + RAVI;

        assertThat(call(HttpMethod.PUT, path + "/numbers", token, Map.of("numbers", List.of(SALES, EXOPHONE))).getStatusCode().value()).isEqualTo(204);

        JsonNode saved = call(HttpMethod.GET, path + "/settings", token, null).getBody().path("numbers");
        assertThat(saved.findValuesAsText("number")).containsExactly(SALES, EXOPHONE);
        assertThat(saved.findValuesAsText("channel")).containsExactly("WHATSAPP", "CALL");
        for (JsonNode rep : call(HttpMethod.GET, "/api/v1/routing/team", token, null).getBody()) {
            assertThat(rep.path("numbers").findValuesAsText("number")).hasSize(RAVI.toString().equals(rep.path("userId").asText()) ? 2 : 0);
        }
        for (JsonNode number : call(HttpMethod.GET, "/api/v1/routing/numbers", token, null).getBody()) {
            boolean his = Set.of(SALES, EXOPHONE).contains(number.path("number").asText());
            assertThat(number.path("reps").findValuesAsText("userId")).isEqualTo(his ? List.of(RAVI.toString()) : List.of());
        }

        // An unknown number changes nothing; none at all is allowed
        var refused = call(HttpMethod.PUT, path + "/numbers", token, Map.of("numbers", List.of(CARE, "123")));
        assertThat(refused.getStatusCode().value()).isEqualTo(400);
        assertThat(refused.getBody().path("error").asText()).isEqualTo("number_not_found");
        assertThat(team(SALES).chosen()).containsExactly(RAVI);
        assertThat(call(HttpMethod.PUT, path + "/numbers", token, Map.of("numbers", List.of())).getStatusCode().value()).isEqualTo(204);
        assertThat(team(SALES).openToAll()).isTrue();
    }

    @Test
    void aRepCannotReadOrChangeNumbersAndAManagerOnlyChangesReps() {
        String rep = auth.login("ravi@acme.example.test", SEED_PASSWORD).accessToken();
        String manager = auth.login("manager@acme.example.test", SEED_PASSWORD).accessToken();
        Map<String, Object> body = Map.of("numbers", List.of(SALES));

        assertThat(call(HttpMethod.GET, "/api/v1/routing/numbers", rep, null).getStatusCode().value()).isEqualTo(403);
        assertThat(call(HttpMethod.PUT, "/api/v1/routing/reps/" + RAVI + "/numbers", rep, body).getStatusCode().value()).isEqualTo(403);
        assertThat(call(HttpMethod.PUT, "/api/v1/routing/reps/" + MANAGER + "/numbers", manager, body).getStatusCode().is4xxClientError()).isTrue();
        UUID outsider = jdbc.queryForObject("SELECT id FROM common.users WHERE tenant_id <> ? AND role = 'REP' LIMIT 1", UUID.class, TENANT);
        assertThat(call(HttpMethod.PUT, "/api/v1/routing/reps/" + outsider + "/numbers", manager, body).getStatusCode().is4xxClientError()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".rep_number", Integer.class)).isZero();
    }

    @Test
    void aRemovedNumberTakesItsChoicesWithIt() {
        answers(RAVI, SALES, CARE);
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_config WHERE phone_number_id = ?", SALES);

        assertThat(jdbc.queryForList("SELECT phone_number_id FROM " + SCHEMA + ".rep_number WHERE user_id = ?", String.class, RAVI))
                .containsExactly(CARE);
    }
}
