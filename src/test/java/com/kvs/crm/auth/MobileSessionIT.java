package com.kvs.crm.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.kvs.core.service.JwtTokenService;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.mobile.MobileAuthService;
import com.kvs.crm.auth.mobile.MobileSessionCleanup;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.auth.service.UserAdminService.NewUser;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.notification.service.LiveEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.kvs.crm.routing.RoutingFixtures.MANAGER;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sessions of the mobile app over real HTTP (docs/plans/32-mobile-app.md, §5.1): sign-in, a refresh token that works once, the 60
 * seconds for a lost answer, and every way a session ends. The clock is fixed: time passes by moving the row's times back.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class MobileSessionIT {

    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");
    static final String BETA = "0d9c2f7e-3b1a-4e55-8a60-5c2b7f1e9a01";
    static final String CHOSEN = "mobile-password-1";
    static final String OTHER = "mobile-password-2";
    static final String LOGIN = "/api/v1/auth/mobile/login";
    static final String REFRESH = "/api/v1/auth/mobile/refresh";
    static final String LOGOUT = "/api/v1/auth/mobile/logout";
    static final String PUSH_TOKEN = "/api/v1/auth/mobile/push-token";
    static final String ME = "/api/v1/auth/me";

    @Autowired UserAdminService users;
    @Autowired AuthService auth;
    @Autowired MobileAuthService mobile;
    @Autowired MobileSessionCleanup cleanup;
    @Autowired JwtTokenService tokens;
    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate rest;
    @Autowired ApplicationEventPublisher events;
    @Autowired Clock clock;

    @BeforeEach
    void clean() {
        // The JDK's client: HttpURLConnection can't read a 401 on a POST
        rest.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
        String newUsers = "(SELECT id FROM common.users WHERE email LIKE 'new-mobile-%@acme.example.test')";
        jdbc.update("DELETE FROM acmedata.user_audit WHERE target_id IN " + newUsers + " OR actor_id IN " + newUsers);
        jdbc.update("DELETE FROM acmedata.user_branch WHERE user_id IN " + newUsers);
        jdbc.update("DELETE FROM acmedata.rep_profile WHERE user_id IN " + newUsers);
        jdbc.update("DELETE FROM common.users WHERE email LIKE 'new-mobile-%@acme.example.test'");
        jdbc.update("DELETE FROM common.mobile_session");
    }

    @AfterEach
    void leaveNothing() {
        clean();
    }

    // ----- helpers -----

    private static String email(int n) {
        return "new-mobile-" + n + "@acme.example.test";
    }

    /** A rep who still has the temporary password */
    private NewUser newRep(int n) {
        return TenantContext.callAs(TENANT, () -> users.addUser(MANAGER_USER, "Mobile Rep", email(n), null, "REP", 20, 5, "1.00", null));
    }

    /** A rep with a password of their own ({@link #CHOSEN}) */
    private UUID rep(int n) {
        NewUser added = newRep(n);
        TenantContext.runAs(TENANT, () -> users.changeOwnPassword(new UserRef(added.userId(), "REP"), added.temporaryPassword(), CHOSEN));
        return added.userId();
    }

    private ResponseEntity<JsonNode> call(HttpMethod method, String path, String accessToken, Object body) {
        HttpHeaders headers = new HttpHeaders();
        if (accessToken != null) {
            headers.setBearerAuth(accessToken);
        }
        return rest.exchange(path, method, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private ResponseEntity<JsonNode> login(String identifier, String password) {
        return call(HttpMethod.POST, LOGIN, null,
                Map.of("identifier", identifier, "password", password, "platform", "ANDROID", "deviceName", "Redmi 12", "appVersion", "1.0.0"));
    }

    private JsonNode signIn(String identifier, String password) {
        ResponseEntity<JsonNode> answer = login(identifier, password);
        assertThat(answer.getStatusCode().value()).as("%s", answer.getBody()).isEqualTo(200);
        return answer.getBody();
    }

    private ResponseEntity<JsonNode> refresh(String refreshToken) {
        return call(HttpMethod.POST, REFRESH, null, Map.of("refreshToken", refreshToken, "appVersion", "1.0.1"));
    }

    private JsonNode refreshed(String refreshToken) {
        ResponseEntity<JsonNode> answer = refresh(refreshToken);
        assertThat(answer.getStatusCode().value()).as("%s", answer.getBody()).isEqualTo(200);
        return answer.getBody();
    }

    private static String refreshOf(JsonNode session) {
        return session.path("refreshToken").asText();
    }

    private static String accessOf(JsonNode session) {
        return session.path("accessToken").asText();
    }

    private UUID sessionOf(JsonNode session) {
        return UUID.fromString(tokens.claimText(accessOf(session), "sid"));
    }

    private int statusOf(String accessToken) {
        return call(HttpMethod.GET, ME, accessToken, null).getStatusCode().value();
    }

    private void assertEnded(JsonNode session) {
        ResponseEntity<JsonNode> refresh = refresh(refreshOf(session));
        assertThat(refresh.getStatusCode().value()).isEqualTo(401);
        assertThat(refresh.getBody().path("error").asText()).isEqualTo("session_ended");
        ResponseEntity<JsonNode> me = call(HttpMethod.GET, ME, accessOf(session), null);
        assertThat(me.getStatusCode().value()).isEqualTo(401);
        assertThat(me.getBody().path("error").asText()).isEqualTo("token_revoked");
        assertThat(jdbc.queryForObject("SELECT revoked_at IS NOT NULL AND push_token IS NULL FROM common.mobile_session WHERE id = ?",
                Boolean.class, sessionOf(session))).isTrue();
    }

    private void assertAlive(JsonNode session) {
        assertThat(statusOf(accessOf(session))).isEqualTo(200);
        refreshed(refreshOf(session));
    }

    private void pass(UUID session, Duration time) {
        jdbc.update("UPDATE common.mobile_session SET rotated_at = rotated_at - make_interval(secs => ?), "
                + "expires_at = expires_at - make_interval(secs => ?) WHERE id = ?", time.toSeconds(), time.toSeconds(), session);
    }

    private ResponseEntity<JsonNode> savePushToken(String accessToken, String token) {
        Map<String, Object> body = new HashMap<>();
        body.put("token", token);
        return call(HttpMethod.PUT, PUSH_TOKEN, accessToken, body);
    }

    private String pushTokenOf(JsonNode session) {
        return jdbc.queryForObject("SELECT push_token FROM common.mobile_session WHERE id = ?", String.class, sessionOf(session));
    }

    // ----- sign-in -----

    @Test
    void signingInGivesTheWebAppsUserAndASessionForThisPhone() {
        UUID id = rep(1);
        JsonNode session = signIn(email(1), CHOSEN);

        JsonNode web = call(HttpMethod.POST, "/api/v1/auth/login", null, Map.of("email", email(1), "password", CHOSEN)).getBody();
        assertThat(session.path("user")).isEqualTo(web.path("user"));
        assertThat(session.path("user").path("tenantId").asText()).isEqualTo(TENANT);
        assertThat(session.path("expiresAt").asText()).isEqualTo(clock.instant().plus(Duration.ofMinutes(30)).toString());
        assertThat(session.path("refreshExpiresAt").asText()).isEqualTo(clock.instant().plus(Duration.ofDays(30)).toString());
        assertThat(tokens.claimText(accessOf(session), "client")).isEqualTo("mobile");
        assertThat(tokens.claimText(accessOf(session), "userId")).isEqualTo(id.toString());
        assertThat(tokens.claimText(accessOf(session), "tenantId")).isEqualTo(TENANT);
        assertThat(statusOf(accessOf(session))).isEqualTo(200);

        // The session's id and 32 random bytes, and only the hash of the whole is in the database
        assertThat(refreshOf(session)).matches("[0-9a-f-]{36}\\.[A-Za-z0-9_-]{43}")
                .startsWith(tokens.claimText(accessOf(session), "sid") + ".");
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM common.mobile_session");
        assertThat(row).containsEntry("platform", "ANDROID").containsEntry("device_name", "Redmi 12").containsEntry("app_version", "1.0.0");
        assertThat(row.toString()).doesNotContain(refreshOf(session));

        // The web app's token has neither claim, and its answer no refresh token
        assertThat(tokens.claimText(web.path("accessToken").asText(), "sid")).isNull();
        assertThat(tokens.claimText(web.path("accessToken").asText(), "client")).isNull();
        assertThat(web.has("refreshToken")).isFalse();
    }

    @Test
    void signInHasTheWebAppsRulesAndAnswers() {
        rep(2);
        ResponseEntity<JsonNode> wrong = login(email(2), "not-it");
        ResponseEntity<JsonNode> unknown = login("new-mobile-nobody@acme.example.test", "not-it");
        assertThat(wrong.getStatusCode().value()).isEqualTo(401);
        assertThat(wrong.getBody().path("error").asText()).isEqualTo("invalid_credentials");
        assertThat(unknown.getStatusCode().value()).isEqualTo(401);
        assertThat(unknown.getBody()).isEqualTo(wrong.getBody());

        // Wrong passwords on the phone and on the web count together
        for (int i = 0; i < 2; i++) {
            login(email(2), "not-it");
            call(HttpMethod.POST, "/api/v1/auth/login", null, Map.of("email", email(2), "password", "not-it"));
        }
        assertThat(login(email(2), CHOSEN).getStatusCode().value()).isEqualTo(429);
        assertThat(login(email(2), CHOSEN).getBody().path("error").asText()).isEqualTo("too_many_attempts");
        auth.clearSignInLock(email(2));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM common.mobile_session", Integer.class)).isZero();
    }

    @Test
    void anIncompleteSignInIsABadRequest() {
        rep(3);
        for (Map<String, String> body : List.of(
                Map.of("identifier", email(3), "password", CHOSEN),
                Map.of("identifier", email(3), "password", CHOSEN, "platform", "WINDOWS"),
                Map.of("identifier", email(3), "platform", "IOS"),
                Map.of("password", CHOSEN, "platform", "IOS"))) {
            ResponseEntity<JsonNode> answer = call(HttpMethod.POST, LOGIN, null, body);
            assertThat(answer.getStatusCode().value()).isEqualTo(400);
            assertThat(answer.getBody().path("error").asText()).isEqualTo("bad_request");
        }
    }

    // ----- refresh -----

    @Test
    void aRefreshTokenWorksOnceAndMovesTheEndOn() {
        rep(4);
        JsonNode first = signIn(email(4), CHOSEN);
        pass(sessionOf(first), Duration.ofDays(29));

        JsonNode second = refreshed(refreshOf(first));

        assertThat(refreshOf(second)).isNotEqualTo(refreshOf(first));
        assertThat(sessionOf(second)).isEqualTo(sessionOf(first));
        assertThat(second.path("user")).isEqualTo(first.path("user"));
        assertThat(second.path("refreshExpiresAt").asText()).isEqualTo(clock.instant().plus(Duration.ofDays(30)).toString());
        assertThat(jdbc.queryForObject("SELECT app_version FROM common.mobile_session", String.class)).isEqualTo("1.0.1");
        JsonNode third = refreshed(refreshOf(second));
        assertThat(refreshOf(third)).isNotEqualTo(refreshOf(second));
        assertAlive(third);
    }

    @Test
    void aPhoneThatLostTheAnswerGetsItAgainForAMinute() {
        rep(5);
        JsonNode first = signIn(email(5), CHOSEN);
        JsonNode lost = refreshed(refreshOf(first));

        // However often the phone asks again, it is the same new token: the one of an answer that comes late still works
        JsonNode again = refreshed(refreshOf(first));
        pass(sessionOf(first), Duration.ofSeconds(50));
        JsonNode andAgain = refreshed(refreshOf(first));
        assertThat(refreshOf(again)).isEqualTo(refreshOf(lost));
        assertThat(refreshOf(andAgain)).isEqualTo(refreshOf(lost));
        assertThat(statusOf(accessOf(andAgain))).isEqualTo(200);

        pass(sessionOf(first), Duration.ofHours(1));
        assertAlive(lost);
    }

    @Test
    void theRepeatWorksAfterARestartToo() {
        rep(6);
        JsonNode first = signIn(email(6), CHOSEN);
        refreshed(refreshOf(first));
        ((Map<?, ?>) ReflectionTestUtils.getField(mobile, "given")).clear(); // what a restart does

        JsonNode again = refreshed(refreshOf(first));
        JsonNode andAgain = refreshed(refreshOf(first));

        assertThat(refreshOf(andAgain)).isEqualTo(refreshOf(again));
        pass(sessionOf(first), Duration.ofHours(1));
        assertAlive(again);
    }

    @Test
    void refreshesAtTheSameMomentAllGetTheSameWorkingToken() throws Exception {
        rep(7);
        JsonNode first = signIn(email(7), CHOSEN);
        int many = 8;
        ExecutorService pool = Executors.newFixedThreadPool(many);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<JsonNode>> answers = new ArrayList<>();
        for (int i = 0; i < many; i++) {
            answers.add(pool.submit(() -> {
                go.await();
                return refreshed(refreshOf(first));
            }));
        }
        go.countDown();
        List<JsonNode> sessions = new ArrayList<>();
        for (Future<JsonNode> answer : answers) {
            sessions.add(answer.get());
        }
        pool.shutdown();

        assertThat(sessions.stream().map(MobileSessionIT::refreshOf).distinct()).hasSize(1);
        assertThat(sessions).allSatisfy(s -> assertThat(statusOf(accessOf(s))).isEqualTo(200));
        pass(sessionOf(first), Duration.ofHours(1));
        assertAlive(sessions.get(0));
    }

    @Test
    void usingAnOldTokenAfterAMinuteEndsTheSessionForEveryoneWhoHasIt() {
        rep(8);
        JsonNode first = signIn(email(8), CHOSEN);
        JsonNode second = refreshed(refreshOf(first));
        savePushToken(accessOf(second), "ExponentPushToken[reused]");
        pass(sessionOf(first), Duration.ofSeconds(61));

        ResponseEntity<JsonNode> reuse = refresh(refreshOf(first));

        assertThat(reuse.getStatusCode().value()).isEqualTo(401);
        assertThat(reuse.getBody().path("error").asText()).isEqualTo("session_ended");
        assertEnded(second);
    }

    @Test
    void anUnknownTokenIsRefusedAndChangesNothing() {
        rep(9);
        JsonNode first = signIn(email(9), CHOSEN);
        JsonNode third = refreshed(refreshOf(refreshed(refreshOf(first))));

        for (String token : List.of("x".repeat(43), "", ".", UUID.randomUUID() + "." + "x".repeat(43), "x".repeat(36) + "." + "x".repeat(43))) {
            ResponseEntity<JsonNode> answer = refresh(token);
            assertThat(answer.getStatusCode().value()).isEqualTo(401);
            assertThat(answer.getBody().path("error").asText()).isEqualTo("session_ended");
        }
        assertAlive(third);
    }

    /** A thief copied the phone's token and refreshed twice before the phone woke up: the row knows neither hash of it any more */
    @Test
    void aTokenFromLongAgoStillEndsItsSession() {
        rep(21);
        JsonNode phones = signIn(email(21), CHOSEN);
        JsonNode other = signIn(email(21), CHOSEN);
        JsonNode thiefs = refreshed(refreshOf(refreshed(refreshOf(phones))));
        savePushToken(accessOf(thiefs), "ExponentPushToken[thief]");

        ResponseEntity<JsonNode> answer = refresh(refreshOf(phones));

        assertThat(answer.getStatusCode().value()).isEqualTo(401);
        assertThat(answer.getBody().path("error").asText()).isEqualTo("session_ended");
        assertEnded(thiefs);
        assertAlive(other);
    }

    @Test
    void oldSessionsAreDeletedAMonthAfterTheirEnd() {
        rep(22);
        List<UUID> sessions = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            sessions.add(sessionOf(signIn(email(22), CHOSEN)));
        }
        Instant now = clock.instant();
        Timestamp longAgo = Timestamp.from(now.minus(Duration.ofDays(31)));
        Timestamp lately = Timestamp.from(now.minus(Duration.ofDays(29)));
        jdbc.update("UPDATE common.mobile_session SET revoked_at = ? WHERE id = ?", longAgo, sessions.get(0));
        jdbc.update("UPDATE common.mobile_session SET expires_at = ? WHERE id = ?", longAgo, sessions.get(1));
        jdbc.update("UPDATE common.mobile_session SET revoked_at = ? WHERE id = ?", lately, sessions.get(2));
        jdbc.update("UPDATE common.mobile_session SET expires_at = ? WHERE id = ?", lately, sessions.get(3));

        assertThat(cleanup.deleteOld(now)).isEqualTo(2);

        assertThat(jdbc.queryForList("SELECT id FROM common.mobile_session", UUID.class)).containsExactlyInAnyOrderElementsOf(sessions.subList(2, 5));
    }

    @Test
    void aSessionEndsThirtyDaysAfterItsLastRefresh() {
        rep(10);
        JsonNode session = signIn(email(10), CHOSEN);
        pass(sessionOf(session), Duration.ofDays(30));
        assertThat(refresh(refreshOf(session)).getStatusCode().value()).isEqualTo(401);
        assertEnded(session);
    }

    // ----- what ends a session -----

    @Test
    void aResetEndsEverySessionOfTheUserAndNobodyElses() {
        UUID user = rep(11);
        rep(12);
        JsonNode phone = signIn(email(11), CHOSEN);
        JsonNode tablet = signIn(email(11), CHOSEN);
        JsonNode other = signIn(email(12), CHOSEN);
        savePushToken(accessOf(phone), "ExponentPushToken[reset-1]");

        TenantContext.runAs(TENANT, () -> users.resetPassword(MANAGER_USER, user));

        assertEnded(phone);
        assertEnded(tablet);
        assertAlive(other);
    }

    @Test
    void aDeactivatedUsersSessionsEndAndStayEndedWhenTheyComeBack() {
        UUID user = rep(13);
        JsonNode session = signIn(email(13), CHOSEN);
        TenantContext.runAs(TENANT, () -> users.setActive(MANAGER_USER, user, false));
        assertEnded(session);
        TenantContext.runAs(TENANT, () -> users.setActive(MANAGER_USER, user, true));
        assertEnded(session);
        assertAlive(signIn(email(13), CHOSEN));
    }

    /** The operator may change an account with psql, which this service doesn't see: the refresh compares it with the user */
    @Test
    void aTokenVersionThatMovedWithoutUsEndsTheSessionAtItsNextRefresh() {
        UUID user = rep(14);
        JsonNode session = signIn(email(14), CHOSEN);
        jdbc.update("UPDATE common.users SET token_version = token_version + 1 WHERE id = ?", user);
        assertThat(refresh(refreshOf(session)).getStatusCode().value()).isEqualTo(401);
        assertEnded(session);
    }

    @Test
    void signingOutWorksAtOnceAndNeverFails() {
        rep(15);
        JsonNode phone = signIn(email(15), CHOSEN);
        JsonNode tablet = signIn(email(15), CHOSEN);
        savePushToken(accessOf(phone), "ExponentPushToken[logout-1]");

        // The app may still send its access token along
        assertThat(call(HttpMethod.POST, LOGOUT, accessOf(phone), Map.of("refreshToken", refreshOf(phone))).getStatusCode().value()).isEqualTo(204);
        assertEnded(phone);
        assertThat(call(HttpMethod.POST, LOGOUT, accessOf(phone), Map.of("refreshToken", refreshOf(phone))).getStatusCode().value()).isEqualTo(204);
        assertThat(call(HttpMethod.POST, LOGOUT, null, Map.of("refreshToken", "nonsense")).getStatusCode().value()).isEqualTo(204);
        assertThat(call(HttpMethod.POST, LOGOUT, null, Map.of()).getStatusCode().value()).isEqualTo(204);
        assertThat(call(HttpMethod.POST, LOGOUT, null, null).getStatusCode().value()).isEqualTo(204);
        assertAlive(tablet);
    }

    @Test
    void changingYourOwnPasswordKeepsThisPhoneAndEndsEverythingElse() {
        rep(16);
        JsonNode phone = signIn(email(16), CHOSEN);
        JsonNode tablet = signIn(email(16), CHOSEN);
        String web = auth.login(email(16), CHOSEN).accessToken();
        savePushToken(accessOf(phone), "ExponentPushToken[change-1]");

        ResponseEntity<JsonNode> refused = call(HttpMethod.POST, "/api/v1/auth/password", accessOf(phone),
                Map.of("currentPassword", "not-it", "newPassword", OTHER));
        assertThat(refused.getBody().path("error").asText()).isEqualTo("invalid_credentials");
        assertThat(statusOf(accessOf(tablet))).isEqualTo(200);

        ResponseEntity<JsonNode> changed = call(HttpMethod.POST, "/api/v1/auth/password", accessOf(phone),
                Map.of("currentPassword", CHOSEN, "newPassword", OTHER));

        assertThat(changed.getStatusCode().value()).isEqualTo(200);
        assertThat(changed.getBody().fieldNames()).toIterable()
                .containsExactlyInAnyOrder("accessToken", "expiresAt", "refreshToken", "refreshExpiresAt", "user");
        assertThat(sessionOf(changed.getBody())).isEqualTo(sessionOf(phone));
        assertThat(pushTokenOf(phone)).isEqualTo("ExponentPushToken[change-1]");
        assertEnded(tablet);
        assertThat(statusOf(web)).isEqualTo(401);
        assertThat(statusOf(accessOf(phone))).isEqualTo(401);
        assertAlive(changed.getBody());
    }

    /** No 60 seconds here: whoever has a copy of the token from before the change must not get the new one */
    @Test
    void theTokenFromBeforeAPasswordChangeIsWorthNothingAtOnce() {
        rep(23);
        JsonNode phone = signIn(email(23), CHOSEN);
        JsonNode changed = call(HttpMethod.POST, "/api/v1/auth/password", accessOf(phone),
                Map.of("currentPassword", CHOSEN, "newPassword", OTHER)).getBody();
        assertThat(statusOf(accessOf(changed))).isEqualTo(200);

        assertThat(refresh(refreshOf(phone)).getStatusCode().value()).isEqualTo(401);

        assertEnded(changed);
    }

    @Test
    void changingItOnTheWebEndsTheUsersPhonesAndTheWebAnswerIsAsBefore() {
        rep(17);
        JsonNode phone = signIn(email(17), CHOSEN);
        ResponseEntity<JsonNode> changed = call(HttpMethod.POST, "/api/v1/auth/password", auth.login(email(17), CHOSEN).accessToken(),
                Map.of("currentPassword", CHOSEN, "newPassword", OTHER));
        assertThat(changed.getBody().fieldNames()).toIterable().containsExactlyInAnyOrder("accessToken", "expiresAt", "user");
        assertThat(statusOf(changed.getBody().path("accessToken").asText())).isEqualTo(200);
        assertEnded(phone);
    }

    // ----- a temporary password -----

    @Test
    void aTemporaryPasswordOpensOnlyTheWayToANewOne() {
        NewUser added = newRep(18);
        JsonNode session = refreshed(refreshOf(signIn(email(18), added.temporaryPassword())));
        assertThat(session.path("user").path("mustChangePassword").asBoolean()).isTrue();
        assertThat(statusOf(accessOf(session))).isEqualTo(200);
        for (ResponseEntity<JsonNode> blocked : List.of(call(HttpMethod.GET, "/api/v1/routing/me", accessOf(session), null),
                savePushToken(accessOf(session), "ExponentPushToken[temporary]"))) {
            assertThat(blocked.getStatusCode().value()).isEqualTo(403);
            assertThat(blocked.getBody().path("error").asText()).isEqualTo("password_change_required");
        }

        JsonNode changed = call(HttpMethod.POST, "/api/v1/auth/password", accessOf(session),
                Map.of("currentPassword", added.temporaryPassword(), "newPassword", CHOSEN)).getBody();

        assertThat(changed.path("user").path("mustChangePassword").asBoolean()).isFalse();
        assertThat(call(HttpMethod.GET, "/api/v1/routing/me", accessOf(changed), null).getStatusCode().value()).isEqualTo(200);
        assertAlive(changed);
    }

    @Test
    void anExpiredTemporaryPasswordIsRefusedAsOnTheWeb() {
        NewUser added = newRep(19);
        jdbc.update("UPDATE common.users SET temp_password_expires_at = ? WHERE id = ?", Timestamp.from(clock.instant()), added.userId());
        ResponseEntity<JsonNode> answer = login(email(19), added.temporaryPassword());
        assertThat(answer.getStatusCode().value()).isEqualTo(401);
        assertThat(answer.getBody().path("error").asText()).isEqualTo("temporary_password_expired");
    }

    // ----- what a token opens -----

    @Test
    void aMobileTokenWorksOnlyWithItsOwnOpenSession() {
        UUID mine = rep(20);
        rep(21);
        JsonNode other = signIn(email(21), CHOSEN);
        int version = jdbc.queryForObject("SELECT token_version FROM common.users WHERE id = ?", Integer.class, mine);
        for (Map<String, Object> claims : List.<Map<String, Object>>of(
                Map.of("client", "mobile", "sid", sessionOf(other).toString()), // another user's session
                Map.of("client", "mobile", "sid", UUID.randomUUID().toString()),
                Map.of("client", "mobile", "sid", "not-a-uuid"),
                Map.of("client", "mobile"),
                Map.of("sid", UUID.randomUUID().toString()))) {
            Map<String, Object> all = new HashMap<>(claims);
            all.putAll(Map.of("userId", mine.toString(), "tenantId", TENANT, "roles", List.of("ROLE_REP"), "tv", version));
            assertThat(statusOf(tokens.generateToken(email(20), all, 60_000))).as("%s", claims).isEqualTo(401);
        }
    }

    @Test
    void theAppCannotTurnItsTokenIntoAWebToken() {
        rep(22);
        JsonNode session = signIn(email(22), CHOSEN);
        ResponseEntity<JsonNode> answer = call(HttpMethod.POST, "/api/v1/auth/refresh", accessOf(session), null);
        assertThat(answer.getStatusCode().value()).isEqualTo(400);
        assertThat(answer.getBody().path("error").asText()).isEqualTo("mobile_session");
        assertThat(call(HttpMethod.POST, "/api/v1/auth/refresh", auth.login(email(22), CHOSEN).accessToken(), null)
                .getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void onlyTheFourCallsArePublic() {
        ResponseEntity<JsonNode> config = call(HttpMethod.GET, "/api/v1/auth/mobile/config?platform=ANDROID", null, null);
        assertThat(config.getStatusCode().value()).isEqualTo(200);
        assertThat(config.getBody().path("minVersion").asText()).isEqualTo("1.0.0");
        assertThat(config.getBody().has("storeUrl")).isTrue();
        assertThat(config.getBody().path("storeUrl").isNull()).isTrue();
        assertThat(call(HttpMethod.GET, "/api/v1/auth/mobile/config", null, null).getStatusCode().value()).isEqualTo(200);

        assertThat(savePushToken(null, "ExponentPushToken[x]").getStatusCode().value()).isEqualTo(401);
        for (String path : List.of("/api/v1/auth/mobile/login/more", "/api/v1/auth/mobile/sessions", "/api/v1/auth/mobile")) {
            assertThat(call(HttpMethod.GET, path, null, null).getStatusCode().value()).as(path).isEqualTo(401);
        }
    }

    // ----- push tokens -----

    @Test
    void aPushTokenNeedsAMobileSessionAndTheRightForm() {
        rep(23);
        ResponseEntity<JsonNode> web = savePushToken(auth.login(email(23), CHOSEN).accessToken(), "ExponentPushToken[abc]");
        assertThat(web.getStatusCode().value()).isEqualTo(400);
        assertThat(web.getBody().path("error").asText()).isEqualTo("not_a_mobile_session");

        JsonNode session = signIn(email(23), CHOSEN);
        for (String wrong : List.of("", "abc", "ExponentPushToken[]", "ExponentPushToken[abc", "xExponentPushToken[abc]", "ExponentPushToken[a b]")) {
            ResponseEntity<JsonNode> answer = savePushToken(accessOf(session), wrong);
            assertThat(answer.getStatusCode().value()).as(wrong).isEqualTo(400);
            assertThat(answer.getBody().path("error").asText()).isEqualTo("bad_push_token");
        }
        assertThat(savePushToken(accessOf(session), "ExponentPushToken[abc-_1]").getStatusCode().value()).isEqualTo(204);
        assertThat(pushTokenOf(session)).isEqualTo("ExponentPushToken[abc-_1]");
        assertThat(savePushToken(accessOf(session), null).getStatusCode().value()).isEqualTo(204);
        assertThat(pushTokenOf(session)).isNull();
    }

    @Test
    void aPhonesPushTokenMovesToWhoeverSignsInOnItAlsoFromAnotherTenant() {
        rep(24);
        JsonNode before = signIn(email(24), CHOSEN);
        savePushToken(accessOf(before), "ExponentPushToken[shared]");
        JsonNode beta = signIn("neel@beta.example.test", "dev-only-password");
        assertThat(tokens.claimText(accessOf(beta), "tenantId")).isEqualTo(BETA);

        assertThat(savePushToken(accessOf(beta), "ExponentPushToken[shared]").getStatusCode().value()).isEqualTo(204);

        assertThat(pushTokenOf(beta)).isEqualTo("ExponentPushToken[shared]");
        assertThat(pushTokenOf(before)).isNull();
        // The first user's session itself goes on
        assertAlive(before);
    }

    @Test
    void withPushOffNoJobIsQueued() {
        UUID user = rep(25);
        JsonNode session = signIn(email(25), CHOSEN);
        savePushToken(accessOf(session), "ExponentPushToken[off]");
        jdbc.update("DELETE FROM acmedata.job");
        TenantContext.runAs(TENANT, () -> events.publishEvent(LiveEvent.toRep(TENANT, user, "lead.assigned", Map.of("dealId", UUID.randomUUID()))));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.job", Integer.class)).isZero();
    }
}
