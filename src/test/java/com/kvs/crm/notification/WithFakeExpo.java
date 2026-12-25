package com.kvs.crm.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.messaging.JobHandler;
import com.kvs.core.messaging.JobWorker;
import com.kvs.core.tenancy.TenantJobs;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.notification.push.PushJob;
import com.kvs.crm.notification.push.PushReceiptJob;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Tests with push alerts on, sent to {@link FakeExpo}, at the fixed clock. One base class, so they share one application context.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestClockConfig.class)
public abstract class WithFakeExpo {

    protected static final String EXPO_ACCESS_TOKEN = "sentinel-expo-access-token";
    /** The password of the seeded users (database/master/04 and 04b) */
    protected static final String SEED_PASSWORD = "dev-only-password";

    @DynamicPropertySource
    static void pointExpoAtTheFake(DynamicPropertyRegistry registry) {
        registry.add("crm.push.access-token", () -> EXPO_ACCESS_TOKEN);
        registry.add("crm.push.base-url", FakeExpo::url);
        registry.add("crm.push.timeout-seconds", () -> 1);
    }

    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected ObjectMapper json;
    @Autowired protected TestRestTemplate rest;
    @Autowired private TenantJobs tenantJobs;
    @Autowired private TransactionTemplate tx;
    @Autowired private PushJob pushJob;
    @Autowired private PushReceiptJob receiptJob;

    /** A phone signed in to the mobile app, with the push token it saved */
    protected record SignedInPhone(UUID session, String accessToken, String refreshToken, String pushToken) {
    }

    /** No phones, no jobs and nobody kept available, in both dev tenants */
    protected void noPhones() {
        FakeExpo.reset();
        jdbc.update("DELETE FROM common.mobile_session");
        for (String schema : List.of("acmedata", "betadata")) {
            jdbc.update("DELETE FROM " + schema + ".job");
            jdbc.update("UPDATE " + schema + ".rep_profile SET available_until = NULL");
        }
    }

    /** Signs in over HTTP and saves a push token (none when null) */
    protected SignedInPhone phone(String email, String pushToken) {
        ResponseEntity<JsonNode> answer = call(HttpMethod.POST, "/api/v1/auth/mobile/login", null,
                Map.of("identifier", email, "password", SEED_PASSWORD, "platform", "ANDROID", "deviceName", "Test phone", "appVersion", "1.0.0"));
        if (answer.getStatusCode().value() != 200) {
            throw new IllegalStateException("Sign-in of " + email + " answered " + answer);
        }
        String access = answer.getBody().path("accessToken").asText();
        UUID session = UUID.fromString(claims(access).path("sid").asText());
        if (pushToken != null) {
            savePushToken(access, pushToken);
        }
        return new SignedInPhone(session, access, answer.getBody().path("refreshToken").asText(), pushToken);
    }

    private JsonNode claims(String accessToken) {
        try {
            return json.readTree(Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    protected void savePushToken(String accessToken, String pushToken) {
        Map<String, Object> body = new HashMap<>();
        body.put("token", pushToken);
        ResponseEntity<JsonNode> saved = call(HttpMethod.PUT, "/api/v1/auth/mobile/push-token", accessToken, body);
        if (saved.getStatusCode().value() != 204) {
            throw new IllegalStateException("Saving the push token answered " + saved);
        }
    }

    protected ResponseEntity<JsonNode> call(HttpMethod method, String path, String accessToken, Object body) {
        // The JDK's client: HttpURLConnection can't read a 401 on a POST
        rest.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
        HttpHeaders headers = new HttpHeaders();
        if (accessToken != null) {
            headers.setBearerAuth(accessToken);
        }
        return rest.exchange(path, method, new HttpEntity<>(body, headers), JsonNode.class);
    }

    /** One pass of a real job worker over the due push jobs, on this thread. Returns how many it ran. */
    protected int runPushJobs() {
        List<JobHandler> handlers = List.of(pushJob, receiptJob);
        return new JobWorker(claimsOneByOne(), json, tenantJobs, handlers, Duration.ofSeconds(1), Duration.ofMinutes(1), 1).pollOnce();
    }

    /**
     * JobWorker's claim asks for one job (LIMIT 1), but Postgres may run that subquery again for each row of a small job table, with
     * a nested loop, and then one pass takes every job that is due. Which plan it picks depends on when autovacuum was last here.
     */
    private JdbcTemplate claimsOneByOne() {
        return new JdbcTemplate(jdbc.getDataSource()) {
            @Override
            public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
                return tx.execute(status -> {
                    execute("SET LOCAL enable_nestloop = off");
                    return super.query(sql, mapper, args);
                });
            }
        };
    }

    /** One worker pass takes one job for each thread it has, so ask until nothing is due */
    protected void runAllPushJobs() {
        while (runPushJobs() > 0) {
            // again
        }
    }

    protected List<String> jobStatuses(String schema, String type) {
        return jdbc.queryForList("SELECT status FROM " + schema + ".job WHERE job_type = ? ORDER BY created_at", String.class, type);
    }

    protected List<Map<String, Object>> pushJobs(String schema) {
        return jdbc.queryForList("SELECT payload->>'type' AS type, payload->>'userId' AS user_id, payload->>'dealId' AS deal_id, payload::text AS payload "
                + "FROM " + schema + ".job WHERE job_type = 'notification.push' ORDER BY created_at, payload->>'userId'");
    }
}
