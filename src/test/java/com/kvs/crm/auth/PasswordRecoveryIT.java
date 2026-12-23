package com.kvs.crm.auth;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.RecoveryCodeSender;
import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.auth.service.UserAdminService.NewUser;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static com.kvs.crm.routing.RoutingFixtures.MANAGER;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * Forgot password over HTTP (plan 12, Phase 3). The WhatsApp sender is replaced by a mock, so no message is sent; the test
 * reads the code the service would have sent.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "crm.log-bodies=true")
@ActiveProfiles("test")
class PasswordRecoveryIT {

    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");
    /** The password a rep has before a recovery: set by the rep, not temporary */
    static final String FIRST = "first-password-1";
    static final String CHOSEN = "recovered-password-1";
    static final String REQUEST = "/api/v1/auth/password-recovery/request";
    static final String CONFIRM = "/api/v1/auth/password-recovery/confirm";

    @MockBean RecoveryCodeSender sender;
    @Autowired UserAdminService users;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate rest;

    @BeforeEach
    void removeEarlierTestUsers() {
        // A 401 on a POST makes HttpURLConnection want to resend the body; it can only do that when the body is buffered
        SimpleClientHttpRequestFactory buffered = new SimpleClientHttpRequestFactory();
        buffered.setOutputStreaming(false);
        rest.getRestTemplate().setRequestFactory(buffered);

        String newUsers = "(SELECT id FROM common.users WHERE email LIKE 'new-recover-%@acme.example.test')";
        jdbc.update("DELETE FROM common.password_recovery WHERE user_id IN " + newUsers);
        jdbc.update("DELETE FROM acmedata.user_audit WHERE target_id IN " + newUsers + " OR actor_id IN " + newUsers);
        jdbc.update("DELETE FROM acmedata.user_branch WHERE user_id IN " + newUsers);
        jdbc.update("DELETE FROM acmedata.rep_profile WHERE user_id IN " + newUsers);
        jdbc.update("DELETE FROM common.users WHERE email LIKE 'new-recover-%@acme.example.test'");
    }

    /** A rep with a password set (not temporary), so the recovery is the only way in */
    private NewUser addRep(String email, String phone) {
        NewUser added = TenantContext.callAs(TENANT,
                () -> users.addUser(MANAGER_USER, "Recover Rep", email, phone, "REP", 20, 5, "1.00", null));
        TenantContext.runAs(TENANT, () -> users.changeOwnPassword(new UserRef(added.userId(), "REP"), added.temporaryPassword(), FIRST));
        return added;
    }

    private ResponseEntity<String> post(String path, Object body) {
        return rest.postForEntity(path, body, String.class);
    }

    private ResponseEntity<String> get(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    /** The code the service sent for this phone (the mock records it), waiting for the background send */
    private String codeSentTo(String phoneDigits, int sendNumber) {
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(sender, timeout(5000).times(sendNumber)).send(eq(TENANT), eq(phoneDigits), code.capture());
        List<String> all = code.getAllValues();
        return all.get(all.size() - 1);
    }

    @Test
    void anUnknownNameGetsTheSameAnswerAndNoCode() {
        ResponseEntity<String> answer = post(REQUEST, Map.of("identifier", "new-recover-nobody@acme.example.test"));

        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(answer.getBody()).contains("If an account matches");
        verify(sender, after(500).never()).send(any(), any(), any());
    }

    @Test
    void theCodeGoesToThePhoneAndSetsANewPassword() {
        addRep("new-recover-1@acme.example.test", "+919911100001");
        String oldToken = auth.login("new-recover-1@acme.example.test", FIRST).accessToken();

        assertThat(post(REQUEST, Map.of("identifier", "new-recover-1@acme.example.test")).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String code = codeSentTo("919911100001", 1);
        assertThat(code).matches("\\d{6}");

        ResponseEntity<String> done = post(CONFIRM, Map.of("identifier", "new-recover-1@acme.example.test", "otp", code, "newPassword", CHOSEN));
        assertThat(done.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(auth.login("new-recover-1@acme.example.test", CHOSEN).accessToken()).isNotBlank();
        // The session from before the recovery ends at once
        assertThat(get("/api/v1/auth/me", oldToken).getBody()).contains("token_revoked");
        // A used code does not work again
        assertThat(post(CONFIRM, Map.of("identifier", "new-recover-1@acme.example.test", "otp", code, "newPassword", "another-password-9")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void aPhoneNumberAlsoFindsTheAccount() {
        addRep("new-recover-2@acme.example.test", "+919911100002");

        post(REQUEST, Map.of("identifier", "+91 99111 00002"));
        String code = codeSentTo("919911100002", 1);

        assertThat(post(CONFIRM, Map.of("identifier", "9911100002", "otp", code, "newPassword", CHOSEN)).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    void fiveWrongCodesUseUpTheCode() {
        addRep("new-recover-3@acme.example.test", "+919911100003");
        post(REQUEST, Map.of("identifier", "new-recover-3@acme.example.test"));
        String code = codeSentTo("919911100003", 1);
        String wrong = code.equals("000000") ? "111111" : "000000";

        for (int i = 0; i < 5; i++) {
            ResponseEntity<String> r = post(CONFIRM, Map.of("identifier", "new-recover-3@acme.example.test", "otp", wrong, "newPassword", CHOSEN));
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(r.getBody()).contains("invalid_code");
        }
        // Even the right code is refused now
        ResponseEntity<String> blocked = post(CONFIRM, Map.of("identifier", "new-recover-3@acme.example.test", "otp", code, "newPassword", CHOSEN));
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(blocked.getBody()).contains("too_many_attempts");
    }

    @Test
    void aNewCodeReplacesTheOldOne() {
        addRep("new-recover-4@acme.example.test", "+919911100004");
        post(REQUEST, Map.of("identifier", "new-recover-4@acme.example.test"));
        String first = codeSentTo("919911100004", 1);
        post(REQUEST, Map.of("identifier", "new-recover-4@acme.example.test"));
        String second = codeSentTo("919911100004", 2);
        if (first.equals(second)) {
            return; // one code in a million: nothing to tell apart
        }

        assertThat(post(CONFIRM, Map.of("identifier", "new-recover-4@acme.example.test", "otp", first, "newPassword", CHOSEN)).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(CONFIRM, Map.of("identifier", "new-recover-4@acme.example.test", "otp", second, "newPassword", CHOSEN)).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    void aFourthCodeInAnHourIsNotSent() {
        addRep("new-recover-5@acme.example.test", "+919911100005");
        for (int i = 0; i < 4; i++) {
            assertThat(post(REQUEST, Map.of("identifier", "new-recover-5@acme.example.test")).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        }

        codeSentTo("919911100005", 3);
        verify(sender, after(500).times(3)).send(any(), any(), any());
    }

    @Test
    void aDeactivatedUserGetsNoCode() {
        NewUser added = addRep("new-recover-6@acme.example.test", "+919911100006");
        TenantContext.runAs(TENANT, () -> users.setActive(MANAGER_USER, added.userId(), false));

        assertThat(post(REQUEST, Map.of("identifier", "new-recover-6@acme.example.test")).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        verify(sender, after(500).never()).send(any(), any(), any());
    }

    @Test
    void aWrongFormatCodeIsRefusedWithoutAccountDetails() {
        addRep("new-recover-7@acme.example.test", "+919911100007");

        ResponseEntity<String> r = post(CONFIRM, Map.of("identifier", "new-recover-7@acme.example.test", "otp", "12", "newPassword", CHOSEN));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r.getBody()).contains("invalid_code").doesNotContain("new-recover-7");
    }

    @Test
    void theCodeAndTheNewPasswordNeverReachTheLog() {
        addRep("new-recover-8@acme.example.test", "+919911100008");
        ch.qos.logback.classic.Logger root = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(ch.qos.logback.classic.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        root.addAppender(captured);
        String code;
        try {
            post(REQUEST, Map.of("identifier", "new-recover-8@acme.example.test"));
            code = codeSentTo("919911100008", 1);
            post(CONFIRM, Map.of("identifier", "new-recover-8@acme.example.test", "otp", code, "newPassword", CHOSEN));
        } finally {
            root.detachAppender(captured);
        }

        // The request logging is on in this class (crm.log-bodies; a server has it off), so the confirm call was logged, and the code and the password were masked in it
        assertThat(captured.list).extracting(ILoggingEvent::getFormattedMessage).anyMatch(m -> m.contains("password-recovery/confirm"));
        assertThat(captured.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(m -> m.contains("\"" + code + "\"") || m.contains(CHOSEN));
    }
}
