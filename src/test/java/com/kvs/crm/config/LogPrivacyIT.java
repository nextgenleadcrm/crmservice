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
import com.kvs.crm.routing.RoutingFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.SCHEMA;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * A patient's message, name and phone number never reach the log: not when the message arrives and is saved, not when staff
 * read it, and not in a database error. Uses the levels of application.yml, where com.kvs.crm logs at debug.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class LogPrivacyIT {

    static final String PHONE = "919900000731";
    static final String NAME = "Zubeida Logcheck";
    static final String TEXT = "my private symptom 7f3a";

    @Autowired TestRestTemplate rest;
    @Autowired AuthService auth;
    @Autowired WebhookIntake intake;
    @Autowired WhatsAppInboundJob job;
    @Autowired JdbcTemplate jdbc;

    final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeEach
    void start() {
        clean();
        RoutingFixtures.tenantNumber(jdbc, "1234567890", true);
        logged.start();
        root().addAppender(logged);
    }

    @AfterEach
    void stop() {
        root().detachAppender(logged);
        clean();
    }

    private void clean() {
        jdbc.execute("DELETE FROM " + SCHEMA + ".webhook_event");
        jdbc.execute("DELETE FROM " + SCHEMA + ".job");
        RoutingFixtures.cleanLeads(jdbc);
    }

    private static Logger root() {
        return (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    }

    /** Checked by hand, so a failure names the logger and not the patient's data */
    private void assertNothingPrivateLogged() {
        assertThat(logged.list.stream().filter(e -> {
            String line = e.getFormattedMessage() + (e.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(e.getThrowableProxy()));
            return line.contains(PHONE) || line.contains(NAME) || line.contains(TEXT);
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

        assertThat(logged.list).as("the capture works: the service logs at debug").isNotEmpty();
        assertNothingPrivateLogged();
    }

    @Test
    void aDatabaseErrorDoesNotQuoteTheRow() {
        RoutingFixtures.contact(jdbc, "+" + PHONE, null);

        DataIntegrityViolationException e = catchThrowableOfType(() -> RoutingFixtures.contact(jdbc, "+" + PHONE, null),
                DataIntegrityViolationException.class);

        assertThat(e.getMessage()).contains("ux_contacts_phone").doesNotContain(PHONE);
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
