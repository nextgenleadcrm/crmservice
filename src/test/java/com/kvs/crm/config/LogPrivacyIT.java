package com.kvs.crm.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.kvs.core.messaging.JobContext;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.channel.job.WhatsAppInboundJob;
import com.kvs.crm.channel.service.WebhookIntake;
import com.kvs.crm.notification.FakeExpo;
import com.kvs.crm.notification.WithFakeExpo;
import com.kvs.crm.notification.service.LiveEvent;
import com.kvs.crm.routing.RoutingFixtures;
import com.kvs.crm.routing.service.RoutingEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.SCHEMA;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * A patient's message, name and phone number never reach the log: not when the message arrives and is saved, not when staff
 * read it, and not in a database error. Neither do the tokens of the mobile app, and its alerts name no patient. Uses the levels
 * of application.yml, where com.kvs.crm logs at debug.
 */
class LogPrivacyIT extends WithFakeExpo {

    static final String PHONE = "919900000731";
    static final String NAME = "Zubeida Logcheck";
    static final String TEXT = "my private symptom 7f3a";
    /** Written at debug before each test: without it in the capture, finding nothing private would prove nothing */
    static final String CAPTURED = "log privacy check";

    @Autowired AuthService auth;
    @Autowired RoutingEngine routing;
    @Autowired WebhookIntake intake;
    @Autowired WhatsAppInboundJob job;
    @Autowired ApplicationEventPublisher events;

    final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeEach
    void start() {
        clean();
        RoutingFixtures.tenantNumber(jdbc, "1234567890", true);
        logged.start();
        root().addAppender(logged);
        LoggerFactory.getLogger("com.kvs.crm.config.LogPrivacyCheck").debug(CAPTURED);
    }

    @AfterEach
    void stop() {
        root().detachAppender(logged);
        clean();
    }

    private void clean() {
        jdbc.execute("DELETE FROM " + SCHEMA + ".webhook_event");
        noPhones();
        RoutingFixtures.cleanLeads(jdbc);
    }

    private static Logger root() {
        return (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    }

    /** Checked by hand, so a failure names the logger and not the patient's data */
    private void assertNothingPrivateLogged(String... secrets) {
        List<ILoggingEvent> lines;
        synchronized (logged) {   // logback holds the same lock while it adds a line, and other threads still log
            lines = List.copyOf(logged.list);
        }
        assertThat(lines).as("the capture works: the service logs at debug").extracting(ILoggingEvent::getMessage).contains(CAPTURED);
        List<String> hidden = new ArrayList<>(List.of(PHONE, NAME, TEXT));
        hidden.addAll(List.of(secrets));
        assertThat(lines.stream().filter(e -> {
            String line = e.getFormattedMessage() + (e.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(e.getThrowableProxy()));
            return hidden.stream().anyMatch(line::contains);
        }).map(ILoggingEvent::getLoggerName).distinct()).isEmpty();
    }

    @Test
    void aMessageThatArrivesAndIsReadIsNotLogged() {
        String body = """
                {"object":"whatsapp_business_account","entry":[{"id":"waba-1","changes":[{"field":"messages","value":{
                  "messaging_product":"whatsapp",
                  "metadata":{"display_phone_number":"15550000000","phone_number_id":"1234567890"},
                  "contacts":[{"profile":{"name":"%s"},"wa_id":"%s"}],
                  "messages":[{"from":"%s","id":"wamid.LOG1","timestamp":"1801000000","type":"text","text":{"body":"%s"}}]
                }}]}]}""".formatted(NAME, PHONE, PHONE, TEXT);
        TenantContext.runAs(TENANT, () -> {
            UUID event = intake.store("WHATSAPP", body.getBytes(StandardCharsets.UTF_8), WhatsAppInboundJob.TYPE);
            try {
                job.run(context(event));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        UUID conversation = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".conversations", UUID.class);

        // Staff read it: both answers hold what must not be in the log
        assertThat(get("/api/v1/inbox/conversations/" + conversation + "/messages")).contains(TEXT);
        assertThat(get("/api/v1/contacts")).contains(NAME);

        assertNothingPrivateLogged();
    }

    @Test
    void aDatabaseErrorDoesNotQuoteTheRow() {
        RoutingFixtures.contact(jdbc, "+" + PHONE, null);

        DataIntegrityViolationException e = catchThrowableOfType(() -> RoutingFixtures.contact(jdbc, "+" + PHONE, null),
                DataIntegrityViolationException.class);

        assertThat(e.getMessage()).contains("ux_contacts_phone").doesNotContain(PHONE);
    }

    @Test
    void aPhonesTokensAreNotLoggedAndItsAlertsNameNoPatient() {
        String token = "ExponentPushToken[log-check-5c1d]";
        SignedInPhone ravi = phone("ravi@acme.example.test", token);
        SignedInPhone manager = phone("manager@acme.example.test", "ExponentPushToken[log-check-manager]");
        String next = call(HttpMethod.POST, "/api/v1/auth/mobile/refresh", null, Map.of("refreshToken", ravi.refreshToken())).getBody()
                .path("refreshToken").asText();
        assertThat(next).hasSize(80);
        assertThat(call(HttpMethod.POST, "/api/v1/auth/mobile/refresh", null, Map.of("refreshToken", "wrong-refresh-9e2b")).getStatusCode().value()).isEqualTo(401);
        assertThat(call(HttpMethod.PUT, "/api/v1/auth/mobile/push-token", ravi.accessToken(), Map.of("token", "wrong-push-9e2b")).getStatusCode().value()).isEqualTo(400);

        // A lead of a patient with a name, a number and a message: assigned, written to, and alerted about
        UUID lead = RoutingFixtures.newLead(jdbc, null, null);
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET name = ?, phone = ? WHERE id = (SELECT contact_id FROM " + SCHEMA + ".deals WHERE id = ?)",
                NAME, "+" + PHONE, lead);
        RoutingFixtures.setAllReps(jdbc, "OFFLINE", 30, 8, "1.00");
        RoutingFixtures.setRep(jdbc, RoutingFixtures.RAVI, "ONLINE", 30, "1.00");
        // Expo's own errors quote the push token
        String quoting = "{\"errors\":[{\"message\":\"" + token + " " + EXPO_ACCESS_TOKEN + "\"}]}";
        TenantContext.runAs(TENANT, () -> {
            routing.route(lead, Set.of(), "NEW", TestClockConfig.MONDAY_11_IST);
            events.publishEvent(LiveEvent.toManagers(TENANT, "alert.created", Map.of("type", "AI_EMERGENCY", "dealId", lead, "message", TEXT)));
        });
        FakeExpo.answer(503, quoting);
        assertThat(runPushJobs()).isPositive();
        FakeExpo.answer(400, quoting);
        runAllPushJobs();
        FakeExpo.answer(200, quoting + " not JSON");
        TenantContext.runAs(TENANT, () -> events.publishEvent(LiveEvent.toRep(TENANT, RoutingFixtures.RAVI, "lead.reassigned", Map.of("dealId", lead, "message", TEXT))));
        runAllPushJobs();
        FakeExpo.answerNormally();
        FakeExpo.refuse(token, "DeviceNotRegistered");
        TenantContext.runAs(TENANT, () -> events.publishEvent(LiveEvent.toRep(TENANT, RoutingFixtures.RAVI, "call.missed", Map.of("dealId", lead, "message", TEXT))));
        runAllPushJobs();

        assertThat(FakeExpo.messages()).hasSizeGreaterThanOrEqualTo(4);
        assertThat(FakeExpo.messages().toString()).doesNotContain(PHONE, NAME, TEXT);
        assertThat(jdbc.queryForList("SELECT payload::text || coalesce(last_error, '') FROM " + SCHEMA + ".job", String.class)).isNotEmpty()
                .allSatisfy(row -> assertThat(row).doesNotContain(PHONE, NAME, TEXT, "ExponentPushToken", EXPO_ACCESS_TOKEN));
        assertNothingPrivateLogged(token, manager.pushToken(), "wrong-push-9e2b", ravi.refreshToken(), next, manager.refreshToken(), "wrong-refresh-9e2b",
                ravi.accessToken(), SEED_PASSWORD, EXPO_ACCESS_TOKEN);
        // The table holds only a hash
        assertThat(jdbc.queryForObject("SELECT count(*) FROM common.mobile_session WHERE refresh_hash IN (?, ?)", Integer.class, ravi.refreshToken(), next)).isZero();
    }

    private String get(String path) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(auth.login("manager@test", "Password@123").accessToken());
        ResponseEntity<String> answer = rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(answer.getStatusCode().value()).isEqualTo(200);
        return answer.getBody();
    }

    /** The minimal context the worker would give the handler */
    private static JobContext context(UUID eventId) {
        return new JobContext() {
            public UUID jobId() { return UUID.randomUUID(); }
            public String tenantId() { return TENANT; }
            public String createdBy() { return null; }
            public int attempt() { return 1; }
            @SuppressWarnings("unchecked")
            public <T> T payload(Class<T> type) { return (T) new WhatsAppInboundJob.Payload(eventId.toString()); }
            public void progress(int done, int total) { }
            public void result(Object result) { }
        };
    }
}
