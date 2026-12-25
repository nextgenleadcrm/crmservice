package com.kvs.crm.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.notification.FakeExpo;
import com.kvs.crm.notification.WithFakeExpo;
import com.kvs.crm.notification.service.LiveHub;
import com.kvs.crm.routing.service.ManualAssignService;
import com.kvs.crm.routing.service.PresenceService;
import com.kvs.crm.routing.service.RoutingTick;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Keep getting leads when the app is closed" (docs/plans/32-mobile-app.md, §5.2): it lasts until the end of the shift with no
 * heartbeat, and each way it ends by itself. The clock stands at Monday 11:00 IST; the seeded reps work 10:00 to 19:00.
 */
class MobileAvailabilityIT extends WithFakeExpo {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;
    static final Instant SHIFT_END = Instant.parse("2026-12-07T13:30:00Z"); // 19:00 IST
    static final String RAVI_MAIL = "ravi@acme.example.test";
    static final String RAVI_PHONE = "ExponentPushToken[ravi-1]";
    static final String AVAILABLE = "/api/v1/routing/me/available";

    @Autowired RoutingTick tick;
    @Autowired PresenceService presence;
    @Autowired UserAdminService users;
    @Autowired AuthService auth;
    @Autowired ManualAssignService assigns;
    @Autowired LiveHub hub;

    @BeforeEach
    void clean() {
        cleanLeads(jdbc);
        noPhones();
        jdbc.update("UPDATE acmedata.rep_profile SET last_seen_at = ?", Timestamp.from(NOW));
        shifts("10:00", "19:00");
    }

    @AfterEach
    void leaveNothing() {
        clean();
        jdbc.update("UPDATE acmedata.rep_profile SET last_seen_at = NULL");
    }

    // ----- helpers -----

    /** Ravi's Monday: pairs of start and end */
    private void shifts(String... times) {
        jdbc.update("DELETE FROM acmedata.rep_shift WHERE user_id = ? AND day_of_week = 1", RAVI);
        for (int i = 0; i < times.length; i += 2) {
            jdbc.update("INSERT INTO acmedata.rep_shift (tenant_id, user_id, day_of_week, start_time, end_time) VALUES (?, ?, 1, ?::time, ?::time)",
                    TENANT, RAVI, times[i], times[i + 1]);
        }
    }

    private ResponseEntity<JsonNode> set(String accessToken, Object on) {
        return call(HttpMethod.PUT, AVAILABLE, accessToken, on == null ? Map.of() : Map.of("on", on));
    }

    private SignedInPhone available() {
        SignedInPhone phone = phone(RAVI_MAIL, RAVI_PHONE);
        ResponseEntity<JsonNode> answer = set(phone.accessToken(), true);
        assertThat(answer.getStatusCode().value()).as("%s", answer.getBody()).isEqualTo(200);
        assertThat(until(RAVI)).isEqualTo(SHIFT_END);
        return phone;
    }

    private void refused(ResponseEntity<JsonNode> answer, String code) {
        assertThat(answer.getStatusCode().value()).isEqualTo(409);
        assertThat(answer.getBody().path("error").asText()).isEqualTo(code);
        assertThat(until(RAVI)).isNull();
    }

    private Instant until(UUID rep) {
        Timestamp t = jdbc.queryForObject("SELECT available_until FROM acmedata.rep_profile WHERE user_id = ?", Timestamp.class, rep);
        return t == null ? null : t.toInstant();
    }

    private String status(UUID rep) {
        return jdbc.queryForObject("SELECT status FROM acmedata.rep_profile WHERE user_id = ?", String.class, rep);
    }

    private void tickAt(Instant now) {
        TenantContext.runAs(TENANT, () -> tick.tickTenant(now));
    }

    /** A lead whose first reply is late */
    private UUID lateLead(UUID owner, int reroutes, Instant due) {
        UUID lead = newLead(jdbc, null, null);
        owns(jdbc, lead, owner);
        pastAssignment(jdbc, lead, owner, "NEW", NOW.minus(Duration.ofMinutes(6)));
        jdbc.update("INSERT INTO acmedata.lead_routing (deal_id, tenant_id, assigned_at, sla_due_at, reroute_count) VALUES (?, ?, ?, ?, ?)",
                lead, TENANT, Timestamp.from(NOW.minus(Duration.ofMinutes(6))), Timestamp.from(due), reroutes);
        return lead;
    }

    private UUID owner(UUID lead) {
        return jdbc.queryForObject("SELECT assigned_to FROM acmedata.deals WHERE id = ?", UUID.class, lead);
    }

    // ----- turning it on -----

    @Test
    void itLastsUntilTheEndOfTheShiftWithTheAppClosed() {
        setRep(jdbc, RAVI, "OFFLINE", 30, "1.00");
        SignedInPhone phone = phone(RAVI_MAIL, RAVI_PHONE);

        ResponseEntity<JsonNode> on = set(phone.accessToken(), true);
        assertThat(on.getStatusCode().value()).isEqualTo(200);
        assertThat(on.getBody()).isEqualTo(json.valueToTree(Map.of("availableUntil", "2026-12-07T13:30:00Z")));
        assertThat(status(RAVI)).isEqualTo("ONLINE");
        JsonNode me = call(HttpMethod.GET, "/api/v1/routing/me", phone.accessToken(), null).getBody();
        assertThat(me.path("availableUntil").asText()).isEqualTo("2026-12-07T13:30:00Z");
        assertThat(me.path("shiftEndsAt").asText()).isEqualTo("2026-12-07T13:30:00Z");
        assertThat(me.path("status").asText()).isEqualTo("ONLINE");

        // No heartbeat for hours. Meena, without it, goes OFFLINE after ten minutes as before.
        tickAt(NOW.plus(Duration.ofMinutes(11)));
        assertThat(status(MEENA)).isEqualTo("OFFLINE");
        tickAt(SHIFT_END.minusSeconds(1));
        assertThat(status(RAVI)).isEqualTo("ONLINE");
        assertThat(until(RAVI)).isEqualTo(SHIFT_END);

        tickAt(SHIFT_END);
        assertThat(status(RAVI)).isEqualTo("OFFLINE");
        assertThat(until(RAVI)).isNull();
    }

    @Test
    void atTheEndOfTheShiftARepWhoIsUsingTheAppStaysOnline() {
        available();
        TenantContext.runAs(TENANT, () -> presence.heartbeat(RAVI, true, SHIFT_END.minusSeconds(60)));
        tickAt(SHIFT_END);
        assertThat(until(RAVI)).isNull();
        assertThat(status(RAVI)).isEqualTo("ONLINE");
        tickAt(SHIFT_END.plus(Duration.ofMinutes(10)));
        assertThat(status(RAVI)).isEqualTo("OFFLINE");
    }

    @Test
    void turningItOnTakesAWaitingLead() {
        setAllReps(jdbc, "OFFLINE", 30, 8, "1.00");
        SignedInPhone phone = phone(RAVI_MAIL, RAVI_PHONE);
        UUID lead = newLead(jdbc, null, null);
        jdbc.update("INSERT INTO acmedata.lead_routing (deal_id, tenant_id, queued_at) VALUES (?, ?, ?)", lead, TENANT, Timestamp.from(NOW.minusSeconds(60)));
        set(phone.accessToken(), true);
        assertThat(owner(lead)).isEqualTo(RAVI);
    }

    @Test
    void withTwoShiftsInADayItLastsUntilTheLaterEnd() {
        shifts("10:00", "12:00", "15:00", "18:00");
        SignedInPhone phone = phone(RAVI_MAIL, RAVI_PHONE);
        assertThat(set(phone.accessToken(), true).getBody().path("availableUntil").asText()).isEqualTo("2026-12-07T12:30:00Z");
    }

    @Test
    void itIsRefusedWithoutAShiftAPhoneOrAProfile() {
        SignedInPhone silent = phone(RAVI_MAIL, null);
        refused(set(silent.accessToken(), true), "no_push");
        // Another phone of the same rep has a token: it is this one that would be closed
        SignedInPhone phone = phone(RAVI_MAIL, RAVI_PHONE);
        refused(set(silent.accessToken(), true), "no_push");
        refused(set(auth.login(RAVI_MAIL, SEED_PASSWORD).accessToken(), true), "no_push");

        for (String[] none : new String[][]{{}, {"08:00", "10:30"}, {"08:00", "11:00"}}) {
            shifts(none);
            refused(set(phone.accessToken(), true), "no_shift_today");
            assertThat(call(HttpMethod.GET, "/api/v1/routing/me", phone.accessToken(), null).getBody().path("shiftEndsAt").isNull()).isTrue();
        }
        shifts("12:00", "19:00"); // it has not begun yet, and that is fine
        assertThat(set(phone.accessToken(), true).getStatusCode().value()).isEqualTo(200);
        set(phone.accessToken(), false);

        setRep(jdbc, RAVI, "LEAVE", 30, "1.00");
        refused(set(phone.accessToken(), true), "on_leave");
        assertThat(status(RAVI)).isEqualTo("LEAVE");

        SignedInPhone manager = phone("manager@acme.example.test", "ExponentPushToken[manager]");
        refused(set(manager.accessToken(), true), "no_rep_profile");
        JsonNode me = call(HttpMethod.GET, "/api/v1/routing/me", manager.accessToken(), null).getBody();
        assertThat(me.has("availableUntil") && me.path("availableUntil").isNull() && me.path("shiftEndsAt").isNull()).isTrue();

        ResponseEntity<JsonNode> nothing = set(phone.accessToken(), null);
        assertThat(nothing.getStatusCode().value()).isEqualTo(400);
        assertThat(nothing.getBody().path("error").asText()).isEqualTo("bad_request");
    }

    // ----- how it ends -----

    @Test
    void turningItOffKeepsTheStatus() {
        SignedInPhone phone = available();
        jdbc.update("UPDATE acmedata.rep_profile SET last_seen_at = ? WHERE user_id = ?", Timestamp.from(NOW.minus(Duration.ofHours(1))), RAVI);
        ResponseEntity<JsonNode> off = set(phone.accessToken(), false);
        assertThat(off.getStatusCode().value()).isEqualTo(200);
        assertThat(off.getBody().has("availableUntil") && off.getBody().path("availableUntil").isNull()).isTrue();
        assertThat(until(RAVI)).isNull();
        tickAt(NOW.plus(Duration.ofMinutes(9)));
        assertThat(status(RAVI)).isEqualTo("ONLINE");
        tickAt(NOW.plus(Duration.ofMinutes(11)));
        assertThat(status(RAVI)).isEqualTo("OFFLINE");
    }

    @Test
    void aBreakOrGoingOfflineEndsIt() {
        for (String status : new String[]{"BREAK", "OFFLINE"}) {
            SignedInPhone phone = available();
            assertThat(call(HttpMethod.PUT, "/api/v1/routing/me/status", phone.accessToken(), Map.of("status", "ONLINE")).getStatusCode().value()).isEqualTo(204);
            assertThat(until(RAVI)).isEqualTo(SHIFT_END);
            assertThat(call(HttpMethod.PUT, "/api/v1/routing/me/status", phone.accessToken(), Map.of("status", status)).getStatusCode().value()).isEqualTo(204);
            assertThat(until(RAVI)).as(status).isNull();
            assertThat(status(RAVI)).isEqualTo(status);
        }
    }

    @Test
    void itEndsWithTheRepsLastPhone() {
        SignedInPhone first = available();
        SignedInPhone second = phone(RAVI_MAIL, "ExponentPushToken[ravi-2]");
        call(HttpMethod.POST, "/api/v1/auth/mobile/logout", null, Map.of("refreshToken", first.refreshToken()));
        assertThat(until(RAVI)).isEqualTo(SHIFT_END);
        savePushToken(second.accessToken(), null);
        assertThat(until(RAVI)).isNull();

        SignedInPhone last = available();
        call(HttpMethod.POST, "/api/v1/auth/mobile/logout", null, Map.of("refreshToken", second.refreshToken()));
        assertThat(until(RAVI)).as("the phone that signed out had no token any more").isEqualTo(SHIFT_END);
        call(HttpMethod.POST, "/api/v1/auth/mobile/logout", null, Map.of("refreshToken", last.refreshToken()));
        assertThat(until(RAVI)).isNull();
    }

    @Test
    void itEndsWhenThePhoneIsNowSomebodyElsesAlsoInAnotherTenant() {
        available();
        phone("meena@acme.example.test", RAVI_PHONE);
        assertThat(until(RAVI)).isNull();

        available();
        phone("neel@beta.example.test", RAVI_PHONE);
        assertThat(until(RAVI)).isNull();

        // The same rep signing in again on the same phone keeps it
        available();
        phone(RAVI_MAIL, RAVI_PHONE);
        assertThat(until(RAVI)).isEqualTo(SHIFT_END);
    }

    @Test
    void itEndsWhenTheSessionDoes() {
        // A refresh token used again after a minute
        SignedInPhone phone = available();
        call(HttpMethod.POST, "/api/v1/auth/mobile/refresh", null, Map.of("refreshToken", phone.refreshToken()));
        assertThat(until(RAVI)).isEqualTo(SHIFT_END);
        jdbc.update("UPDATE common.mobile_session SET rotated_at = rotated_at - interval '61 seconds'");
        assertThat(call(HttpMethod.POST, "/api/v1/auth/mobile/refresh", null, Map.of("refreshToken", phone.refreshToken())).getStatusCode().value()).isEqualTo(401);
        assertThat(until(RAVI)).isNull();

        // A reset, on a rep of its own: the seeded passwords stay
        String mail = "new-available-1@acme.example.test";
        removeNewRep(mail);
        try {
            UserRef manager = new UserRef(MANAGER, "MANAGER");
            var added = TenantContext.callAs(TENANT, () -> users.addUser(manager, "Available Rep", mail, null, "REP", 20, 5, "1.00", null));
            jdbc.update("INSERT INTO common.mobile_session (user_id, tenant_id, refresh_hash, token_version, platform, push_token, push_token_at, expires_at) "
                            + "SELECT id, tenant_id, 'x', token_version, 'IOS', 'ExponentPushToken[new]', ?, ? FROM common.users WHERE id = ?",
                    Timestamp.from(NOW), Timestamp.from(SHIFT_END), added.userId());
            jdbc.update("UPDATE acmedata.rep_profile SET available_until = ? WHERE user_id = ?", Timestamp.from(SHIFT_END), added.userId());
            TenantContext.runAs(TENANT, () -> users.resetPassword(manager, added.userId()));
            assertThat(until(added.userId())).isNull();
        } finally {
            removeNewRep(mail);
        }
    }

    private void removeNewRep(String mail) {
        for (String row : new String[]{"user_audit WHERE target_id", "user_branch WHERE user_id", "rep_profile WHERE user_id"}) {
            jdbc.update("DELETE FROM acmedata." + row + " IN (SELECT id FROM common.users WHERE email = ?)", mail);
        }
        jdbc.update("DELETE FROM common.users WHERE email = ?", mail);
    }

    // ----- a missed lead -----

    @Test
    void oneMissedLeadEndsItAndTellsTheRep() {
        available();
        UUID lead = lateLead(RAVI, 0, NOW.minusSeconds(1));

        tickAt(NOW);

        assertThat(owner(lead)).isNotNull().isNotEqualTo(RAVI);
        assertThat(status(RAVI)).isEqualTo("OFFLINE");
        assertThat(until(RAVI)).isNull();
        assertThat(pushJobs("acmedata")).extracting(j -> j.get("type")).containsExactly("availability.off");
        runAllPushJobs();
        JsonNode message = FakeExpo.messages().get(0);
        assertThat(message.path("to").asText()).isEqualTo(RAVI_PHONE);
        assertThat(message.path("title").asText()).isEqualTo("You are offline");
        assertThat(message.path("body").asText()).isEqualTo("A lead was not answered in time, so you stopped getting new leads.");
        assertThat(message.path("channelId").asText()).isEqualTo("leads");
        assertThat(message.path("data")).isEqualTo(json.valueToTree(Map.of("type", "availability.off", "url", "/me", "userId", RAVI.toString())));
    }

    @Test
    void anUnreachablePhoneGetsNoOtherLeadInTheSameTick() {
        setAllReps(jdbc, "OFFLINE", 30, 8, "1.00");
        setRep(jdbc, MEENA, "ONLINE", 30, "1.00");
        available();
        // Meena's late lead comes first, and Ravi would be the only one to take it
        UUID meenas = lateLead(MEENA, 0, NOW.minusSeconds(60));
        UUID ravis = lateLead(RAVI, 0, NOW.minusSeconds(1));
        tickAt(NOW);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.assignment WHERE deal_id = ? AND to_user_id = ?", Integer.class, meenas, RAVI)).isZero();
        assertThat(owner(ravis)).isEqualTo(MEENA);
        assertThat(status(RAVI)).isEqualTo("OFFLINE");
    }

    @Test
    void aRepWhoIsNotKeptAvailableMissesALeadAsBefore() {
        phone(RAVI_MAIL, RAVI_PHONE);
        UUID lead = lateLead(RAVI, 0, NOW.minusSeconds(1));
        tickAt(NOW);
        assertThat(owner(lead)).isNotEqualTo(RAVI);
        assertThat(status(RAVI)).isEqualTo("ONLINE");
        assertThat(pushJobs("acmedata")).isEmpty();
    }

    /** A lead that waited in the queue past its first-reply deadline has only just got to Ravi, who has missed nothing */
    @Test
    void aLeadGivenByAManagerAfterItsDeadlineIsNoMissedLead() {
        setAllReps(jdbc, "OFFLINE", 30, 8, "1.00");
        available();
        setRep(jdbc, MEENA, "ONLINE", 30, "1.00");
        UUID lead = newLead(jdbc, null, null);
        jdbc.update("INSERT INTO acmedata.lead_routing (deal_id, tenant_id, queued_at, sla_due_at) VALUES (?, ?, ?, ?)",
                lead, TENANT, Timestamp.from(NOW.minusSeconds(400)), Timestamp.from(NOW.minusSeconds(100)));

        TenantContext.runAs(TENANT, () -> assigns.reassign(new UserRef(MANAGER, "MANAGER"), lead, RAVI, null, NOW));
        assertThat(due(lead)).isEqualTo(NOW.plus(Duration.ofMinutes(5)));
        tickAt(NOW.plusSeconds(20));

        assertThat(owner(lead)).isEqualTo(RAVI);
        assertThat(until(RAVI)).isEqualTo(SHIFT_END);
        assertThat(status(RAVI)).isEqualTo("ONLINE");

        // Five minutes later it counts as missed
        tickAt(NOW.plus(Duration.ofMinutes(5)));
        assertThat(owner(lead)).isEqualTo(MEENA);
        assertThat(status(RAVI)).isEqualTo("OFFLINE");
    }

    @Test
    void aDeadlineFromBeforeTheRepHadTheLeadDoesNotEndTheirAvailability() {
        available();
        UUID lead = lateLead(RAVI, 0, NOW.minusSeconds(1));
        jdbc.update("UPDATE acmedata.lead_routing SET assigned_at = ? WHERE deal_id = ?", Timestamp.from(NOW), lead);
        tickAt(NOW);
        assertThat(owner(lead)).isNotEqualTo(RAVI);
        assertThat(until(RAVI)).isEqualTo(SHIFT_END);
        assertThat(status(RAVI)).isEqualTo("ONLINE");
    }

    @Test
    void anAnsweredLeadGetsNoNewDeadlineFromAnAssignment() {
        UUID lead = lateLead(MEENA, 0, NOW);
        jdbc.update("UPDATE acmedata.lead_routing SET sla_due_at = NULL WHERE deal_id = ?", lead);
        jdbc.update("UPDATE acmedata.deals SET first_response_at = ? WHERE id = ?", Timestamp.from(NOW), lead);
        TenantContext.runAs(TENANT, () -> assigns.reassign(new UserRef(MANAGER, "MANAGER"), lead, RAVI, null, NOW));
        assertThat(due(lead)).isNull();
    }

    /** The lead was never routed: the tick must not take it from the person the manager chose */
    @Test
    void aLeadWithoutADeadlineGetsNoneFromAnAssignment() {
        UUID lead = newLead(jdbc, null, null);
        TenantContext.runAs(TENANT, () -> assigns.reassign(new UserRef(MANAGER, "MANAGER"), lead, MANAGER, null, NOW));
        assertThat(due(lead)).isNull();
        tickAt(NOW.plus(Duration.ofMinutes(6)));
        assertThat(owner(lead)).isEqualTo(MANAGER);
    }

    private Instant due(UUID lead) {
        Timestamp t = jdbc.queryForObject("SELECT sla_due_at FROM acmedata.lead_routing WHERE deal_id = ?", Timestamp.class, lead);
        return t == null ? null : t.toInstant();
    }

    // ----- the live stream -----

    /** A WhatsApp call rings only in the web app, so the server must know which of the two reads the stream */
    @Test
    void theStreamOfTheAppIsNoWebStream() throws Exception {
        SignedInPhone phone = phone(RAVI_MAIL, null);
        int before = hub.subscriberCount();
        openStream(phone.accessToken());
        assertThat(hub.subscriberCount()).isEqualTo(before + 1);
        assertThat(hub.hasWebStream(TENANT, RAVI)).isFalse();

        openStream(auth.login(RAVI_MAIL, SEED_PASSWORD).accessToken());
        assertThat(hub.hasWebStream(TENANT, RAVI)).isTrue();
    }

    /** Returns once the server has sent the headers, which is after it has added the stream */
    private void openStream(String accessToken) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(rest.getRootUri() + "/api/v1/notifications/stream"))
                .header("Authorization", "Bearer " + accessToken).build();
        HttpResponse<InputStream> answer = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(answer.statusCode()).isEqualTo(200);
        answer.body().close();
    }

    @Test
    void anEscalatedLeadIsNotTakenAwaySoNothingEnds() {
        available();
        UUID lead = lateLead(RAVI, RoutingTick.MAX_REROUTES, NOW.minusSeconds(1));
        tickAt(NOW);
        assertThat(owner(lead)).isEqualTo(RAVI);
        assertThat(until(RAVI)).isEqualTo(SHIFT_END);
        assertThat(status(RAVI)).isEqualTo("ONLINE");
    }
}
