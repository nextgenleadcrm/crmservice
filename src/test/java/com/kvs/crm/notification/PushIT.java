package com.kvs.crm.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.kvs.core.messaging.JobQueue;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.monitor.DeadJobMonitor;
import com.kvs.crm.notification.push.PushJob;
import com.kvs.crm.notification.push.PushReceiptJob;
import com.kvs.crm.notification.service.LiveEvent;
import com.kvs.crm.routing.service.ManualAssignService;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.routing.service.RoutingTick;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Push alerts (docs/plans/32-mobile-app.md, §5.3) from the live event to a fake Expo: who gets which one, exactly when the change is
 * saved, never late, never twice a minute, and what a failure or a phone that is gone does. The jobs run in a real worker.
 */
class PushIT extends WithFakeExpo {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;
    static final String BETA = "0d9c2f7e-3b1a-4e55-8a60-5c2b7f1e9a01";
    static final String RAVI_PHONE = "ExponentPushToken[ravi-1]";
    static final String MEENA_PHONE = "ExponentPushToken[meena-1]";
    static final String MANAGER_PHONE = "ExponentPushToken[manager-1]";

    @Autowired RoutingEngine routing;
    @Autowired RoutingTick tick;
    @Autowired ManualAssignService assigns;
    @Autowired DeadJobMonitor deadJobs;
    @Autowired JobQueue jobs;
    @Autowired ApplicationEventPublisher events;
    @Autowired TransactionTemplate tx;

    @BeforeEach
    void clean() {
        cleanLeads(jdbc);
        noPhones();
    }

    @AfterEach
    void leaveNothing() {
        clean();
    }

    // ----- helpers -----

    private void publish(LiveEvent event) {
        TenantContext.runAs(event.tenant(), () -> events.publishEvent(event));
    }

    private UUID leadOf(UUID rep) {
        UUID lead = newLead(jdbc, null, null);
        owns(jdbc, lead, rep);
        return lead;
    }

    private void customerWrites(UUID lead) {
        jdbc.update("INSERT INTO acmedata.conversations (tenant_id, contact_id, branch_id) SELECT tenant_id, contact_id, branch_id FROM acmedata.deals "
                + "WHERE id = ? ON CONFLICT DO NOTHING", lead);
        jdbc.update("INSERT INTO acmedata.messages (tenant_id, conversation_id, sender_type, content_text) SELECT c.tenant_id, c.id, 'customer', 'Hello' "
                + "FROM acmedata.conversations c JOIN acmedata.deals d ON d.contact_id = c.contact_id WHERE d.id = ?", lead);
    }

    private void lead(String type, UUID owner, UUID lead) {
        publish(LiveEvent.toOwnerAndManagers(TENANT, owner, type, Map.of("dealId", lead)));
    }

    /** Runs the pushes that are waiting, and returns the messages Expo has had so far */
    private List<JsonNode> sent() {
        runAllPushJobs();
        return FakeExpo.messages();
    }

    private String pushTokenOf(SignedInPhone phone) {
        return jdbc.queryForObject("SELECT push_token FROM common.mobile_session WHERE id = ?", String.class, phone.session());
    }

    private void makeDue(String type) {
        jdbc.update("UPDATE acmedata.job SET run_after = now() WHERE job_type = ? AND status = 'QUEUED'", type);
    }

    // ----- who, what and when -----

    @Test
    void aNewLeadReachesTheRepsPhoneWithNothingAboutThePatient() {
        phone("ravi@acme.example.test", RAVI_PHONE);
        setAllReps(jdbc, "OFFLINE", 30, 8, "1.00");
        setRep(jdbc, RAVI, "ONLINE", 30, "1.00");
        UUID lead = newLead(jdbc, null, null);

        TenantContext.runAs(TENANT, () -> routing.route(lead, Set.of(), "NEW", NOW));

        assertThat(pushJobs("acmedata")).hasSize(1);
        assertThat((String) pushJobs("acmedata").get(0).get("payload")).doesNotContain("Test ").doesNotContain("+9199").doesNotContain(RAVI_PHONE);
        assertThat(sent()).hasSize(1);
        JsonNode message = FakeExpo.messages().get(0);
        assertThat(FakeExpo.calls().get(0).authorization()).isEqualTo("Bearer " + EXPO_ACCESS_TOKEN);
        assertThat(FakeExpo.calls().get(0).path()).isEqualTo("/push/send");
        String tag = "lead.assigned:" + lead;
        assertThat(message).isEqualTo(json.valueToTree(Map.ofEntries(
                Map.entry("to", RAVI_PHONE), Map.entry("title", "New lead"), Map.entry("body", "Reply within 5 minutes."),
                Map.entry("channelId", "leads"), Map.entry("sound", "default"), Map.entry("priority", "high"), Map.entry("ttl", 300),
                Map.entry("tag", tag), Map.entry("collapseId", tag),
                Map.entry("data", Map.of("type", "lead.assigned", "url", "/lead/" + lead, "dealId", lead.toString(), "userId", RAVI.toString())))));
    }

    @Test
    void thePushIsThereExactlyWhenTheChangeIs() {
        phone("ravi@acme.example.test", RAVI_PHONE);
        setAllReps(jdbc, "OFFLINE", 30, 8, "1.00");
        setRep(jdbc, RAVI, "ONLINE", 30, "1.00");
        UUID lead = newLead(jdbc, null, null);

        TenantContext.runAs(TENANT, () -> tx.executeWithoutResult(status -> {
            routing.route(lead, Set.of(), "NEW", NOW);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM job", Integer.class)).as("in the same transaction").isEqualTo(1);
            status.setRollbackOnly();
        }));
        assertThat(pushJobs("acmedata")).as("rolled back").isEmpty();

        TenantContext.runAs(TENANT, () -> tx.executeWithoutResult(status -> routing.route(lead, Set.of(), "NEW", NOW)));
        assertThat(pushJobs("acmedata")).as("committed").hasSize(1);
    }

    @Test
    void aMessageGoesToTheOwnerOnlyAndOnceAMinute() {
        phone("ravi@acme.example.test", RAVI_PHONE);
        phone("meena@acme.example.test", MEENA_PHONE);
        phone("manager@acme.example.test", MANAGER_PHONE);
        UUID lead = leadOf(RAVI);
        UUID other = leadOf(RAVI);

        for (int i = 0; i < 3; i++) {
            customerWrites(lead);
            lead("lead.message", RAVI, lead);
        }
        customerWrites(other);
        lead("lead.message", RAVI, other);
        lead("lead.message", null, other); // nobody owns it: the managers see it in the queue

        assertThat(sent()).extracting(m -> m.path("to").asText()).containsExactly(RAVI_PHONE, RAVI_PHONE);
        assertThat(FakeExpo.messages()).extracting(m -> m.path("data").path("url").asText()).containsExactlyInAnyOrder("/lead/" + lead, "/lead/" + other);
        assertThat(FakeExpo.messages().get(0).path("title").asText()).isEqualTo("New message");
        assertThat(FakeExpo.messages().get(0).path("body").asText()).isEqualTo("A customer has written to you.");
        assertThat(FakeExpo.messages().get(0).path("channelId").asText()).isEqualTo("messages");

        // The minute is over: one more alert, for the two messages after the first and the one that comes now
        aMinutePasses();
        customerWrites(lead);
        lead("lead.message", RAVI, lead);
        assertThat(sent()).hasSize(3);
        aMinutePasses();
        assertThat(sent()).hasSize(3);
    }

    /** The rep has read the first message and closed the app: the one that comes in the same minute must reach them too */
    @Test
    void theLastMessageOfABurstIsToldAtTheEndOfTheMinute() {
        phone("ravi@acme.example.test", RAVI_PHONE);
        UUID lead = leadOf(RAVI);
        customerWrites(lead);
        lead("lead.message", RAVI, lead);
        assertThat(sent()).hasSize(1);

        for (int i = 0; i < 3; i++) {
            customerWrites(lead);
            lead("lead.message", RAVI, lead);
        }
        assertThat(pushJobs("acmedata")).as("never more than one waits").hasSize(2);
        assertThat(jdbc.queryForObject("SELECT extract(epoch FROM max(run_after) - min(run_after)) FROM acmedata.job WHERE job_type = ?", Double.class,
                PushJob.TYPE)).isEqualTo(60.0);
        assertThat(sent()).as("not before the minute is over").hasSize(1);

        aMinutePasses();
        assertThat(sent()).hasSize(2).last().satisfies(m -> assertThat(m.path("title").asText()).isEqualTo("New message"));

        // The AI agent's reply refreshes the open screens with the same event: nobody has written since
        lead("lead.message", RAVI, lead);
        aMinutePasses();
        assertThat(sent()).hasSize(2);
    }

    @Test
    void aMessageThatWaitedIsNotToldWhenItIsAnsweredOrTheLeadIsSomebodyElses() {
        phone("ravi@acme.example.test", RAVI_PHONE);
        List<String> meanwhile = List.of(
                "INSERT INTO acmedata.messages (tenant_id, conversation_id, sender_type, content_text) SELECT c.tenant_id, c.id, 'agent', 'Yes' "
                        + "FROM acmedata.conversations c JOIN acmedata.deals d ON d.contact_id = c.contact_id WHERE d.id = ?",
                "INSERT INTO acmedata.messages (tenant_id, conversation_id, sender_type, content_text) SELECT c.tenant_id, c.id, 'phone_app', 'Yes' "
                        + "FROM acmedata.conversations c JOIN acmedata.deals d ON d.contact_id = c.contact_id WHERE d.id = ?",
                "UPDATE acmedata.deals SET assigned_to = '" + MEENA + "' WHERE id = ?",
                "UPDATE acmedata.deals SET assigned_to = NULL WHERE id = ?");
        for (String change : meanwhile) {
            UUID lead = waitingMessage();
            jdbc.update(change, lead);
            aMinutePasses();
            assertThat(sent()).as(change).hasSize(1);
        }

        // The bot's or the AI agent's reply is not a person's, and neither is an answer from before the last message
        UUID lead = waitingMessage();
        jdbc.update("INSERT INTO acmedata.messages (tenant_id, conversation_id, sender_type, content_text) SELECT c.tenant_id, c.id, 'bot', 'Thanks' "
                + "FROM acmedata.conversations c JOIN acmedata.deals d ON d.contact_id = c.contact_id WHERE d.id = ?", lead);
        aMinutePasses();
        assertThat(sent()).hasSize(2);
        assertThat(jobStatuses("acmedata", PushJob.TYPE)).containsOnly("DONE");
    }

    /** One alert sent, a reply by the rep, and another message that waits for the end of the minute */
    private UUID waitingMessage() {
        jdbc.update("DELETE FROM acmedata.job");
        FakeExpo.reset();
        UUID lead = leadOf(RAVI);
        customerWrites(lead);
        lead("lead.message", RAVI, lead);
        assertThat(sent()).hasSize(1);
        jdbc.update("INSERT INTO acmedata.messages (tenant_id, conversation_id, sender_type, content_text) SELECT c.tenant_id, c.id, 'agent', 'Hello' "
                + "FROM acmedata.conversations c JOIN acmedata.deals d ON d.contact_id = c.contact_id WHERE d.id = ?", lead);
        customerWrites(lead);
        lead("lead.message", RAVI, lead);
        assertThat(jobStatuses("acmedata", PushJob.TYPE)).containsExactlyInAnyOrder("DONE", "QUEUED");
        return lead;
    }

    private void aMinutePasses() {
        jdbc.update("UPDATE acmedata.job SET created_at = created_at - interval '61 seconds', run_after = run_after - interval '61 seconds' WHERE job_type = ?",
                PushJob.TYPE);
    }

    @Test
    void theFirstMessageOfANewLeadIsOneAlertAndAnAgentsReplyIsNone() {
        phone("ravi@acme.example.test", RAVI_PHONE);
        UUID fresh = leadOf(RAVI);
        customerWrites(fresh);
        publish(LiveEvent.toRep(TENANT, RAVI, "lead.assigned", Map.of("dealId", fresh)));
        lead("lead.message", RAVI, fresh);
        assertThat(pushJobs("acmedata")).extracting(j -> j.get("type")).containsExactly("lead.assigned");

        // The AI agent's reply, or a pause by a manager, refreshes the open screens with the same event
        UUID old = leadOf(RAVI);
        customerWrites(old);
        jdbc.update("UPDATE acmedata.messages SET created_at = now() - interval '2 minutes'");
        lead("lead.message", RAVI, old);
        assertThat(pushJobs("acmedata")).hasSize(1);
    }

    @Test
    void aManualAssignmentTellsBothReps() {
        phone("ravi@acme.example.test", RAVI_PHONE);
        phone("meena@acme.example.test", MEENA_PHONE);
        phone("manager@acme.example.test", MANAGER_PHONE);
        UUID lead = leadOf(RAVI);

        TenantContext.runAs(TENANT, () -> assigns.reassign(new UserRef(MANAGER, "MANAGER"), lead, MEENA, "Ravi knows Mr Test", NOW));

        assertThat(sent()).hasSize(2);
        assertThat(FakeExpo.messages()).filteredOn(m -> m.path("to").asText().equals(MEENA_PHONE)).singleElement()
                .satisfies(m -> {
                    assertThat(m.path("title").asText()).isEqualTo("New lead");
                    assertThat(m.path("data").path("type").asText()).isEqualTo("lead.assigned");
                });
        assertThat(FakeExpo.messages()).filteredOn(m -> m.path("to").asText().equals(RAVI_PHONE)).singleElement()
                .satisfies(m -> {
                    assertThat(m.path("title").asText()).isEqualTo("Lead reassigned");
                    assertThat(m.path("body").asText()).isEqualTo("A lead was given to someone else.");
                    assertThat(m.path("data").path("url").asText()).isEqualTo("/");
                });
        assertThat(FakeExpo.messages().toString()).doesNotContain("Mr Test");
    }

    @Test
    void aRepWhoHandsOverALeadGetsNoAlertAboutIt() {
        phone("ravi@acme.example.test", RAVI_PHONE);
        phone("meena@acme.example.test", MEENA_PHONE);
        UUID lead = leadOf(RAVI);

        TenantContext.runAs(TENANT, () -> assigns.reassign(new UserRef(RAVI, "REP"), lead, MEENA, null, NOW));

        assertThat(sent()).hasSize(1);
        assertThat(FakeExpo.messages()).singleElement().satisfies(m -> {
            assertThat(m.path("to").asText()).isEqualTo(MEENA_PHONE);
            assertThat(m.path("title").asText()).isEqualTo("New lead");
        });
    }

    @Test
    void anAlertGoesToTheManagersAndAdminsOfItsTenantOnly() {
        phone("ravi@acme.example.test", RAVI_PHONE);
        phone("manager@acme.example.test", MANAGER_PHONE);
        phone("manager@beta.example.test", "ExponentPushToken[beta-manager]");
        jdbc.update("INSERT INTO common.mobile_session (user_id, tenant_id, refresh_hash, token_version, platform, push_token, push_token_at, expires_at) "
                + "SELECT id, tenant_id, 'x', token_version, 'IOS', 'ExponentPushToken[admin]', ?, ? FROM common.users WHERE email = 'admin@test'",
                Timestamp.from(NOW), Timestamp.from(NOW.plusSeconds(60)));

        // An emergency is also shown to the rep who has the lead: on the open web page, not as a managers' alert on the phone
        publish(LiveEvent.toOwnerAndManagers(TENANT, RAVI, "alert.created", Map.of("type", "AI_EMERGENCY", "message", "Possible emergency")));

        assertThat(sent()).extracting(m -> m.path("to").asText()).containsExactlyInAnyOrder(MANAGER_PHONE, "ExponentPushToken[admin]");
        JsonNode message = FakeExpo.messages().stream().filter(m -> m.path("to").asText().equals(MANAGER_PHONE)).findFirst().orElseThrow();
        assertThat(message.path("title").asText()).isEqualTo("New alert");
        assertThat(message.path("channelId").asText()).isEqualTo("alerts");
        assertThat(message.path("tag").asText()).isEqualTo("alert.created");
        assertThat(message.path("data")).isEqualTo(json.valueToTree(Map.of("type", "alert.created", "url", "/alerts", "userId", MANAGER.toString())));
        assertThat(FakeExpo.messages().toString()).doesNotContain("emergency");

        publish(LiveEvent.toManagers(BETA, "alert.created", Map.of("type", "QUEUE_WAIT")));
        assertThat(sent()).hasSize(3).last().satisfies(m -> assertThat(m.path("to").asText()).isEqualTo("ExponentPushToken[beta-manager]"));
    }

    @Test
    void theWarningComesOnceThoughTheTickSeesTheLeadTwice() {
        phone("ravi@acme.example.test", RAVI_PHONE);
        UUID lead = leadOf(RAVI);
        jdbc.update("INSERT INTO acmedata.lead_routing (deal_id, tenant_id, assigned_at, sla_due_at) VALUES (?, ?, ?, ?)",
                lead, TENANT, Timestamp.from(NOW), Timestamp.from(NOW.plusSeconds(55)));
        TenantContext.runAs(TENANT, () -> tick.tickTenant(NOW));
        TenantContext.runAs(TENANT, () -> tick.tickTenant(NOW.plusSeconds(30)));
        assertThat(sent()).singleElement().satisfies(m -> assertThat(m.path("title").asText()).isEqualTo("Reply now"));
    }

    @Test
    void aMissedCallGoesToTheOwnerAndOtherEventsToNobody() {
        phone("ravi@acme.example.test", RAVI_PHONE);
        phone("manager@acme.example.test", MANAGER_PHONE);
        UUID lead = leadOf(RAVI);
        lead("call.missed", RAVI, lead);
        for (String type : List.of("call.incoming", "call.ended", "message.media", "appointment.booked", "broadcast.progress")) {
            lead(type, RAVI, lead);
        }
        assertThat(sent()).singleElement().satisfies(m -> {
            assertThat(m.path("to").asText()).isEqualTo(RAVI_PHONE);
            assertThat(m.path("title").asText()).isEqualTo("Missed call");
            assertThat(m.path("ttl").asInt()).isEqualTo(900);
        });
    }

    @Test
    void aUserWithoutAPhoneOrWithAnEndedSessionGetsNoJob() {
        UUID lead = leadOf(RAVI);
        phone("ravi@acme.example.test", null);
        publish(LiveEvent.toRep(TENANT, RAVI, "lead.assigned", Map.of("dealId", lead)));
        assertThat(pushJobs("acmedata")).isEmpty();

        SignedInPhone phone = phone("ravi@acme.example.test", RAVI_PHONE);
        for (String ended : List.of("token_version = token_version + 1", "expires_at = '" + NOW + "'")) {
            jdbc.update("UPDATE common.mobile_session SET " + ended + " WHERE id = ?", phone.session());
            publish(LiveEvent.toRep(TENANT, RAVI, "lead.assigned", Map.of("dealId", lead)));
            assertThat(pushJobs("acmedata")).as(ended).isEmpty();
            jdbc.update("UPDATE common.mobile_session s SET token_version = u.token_version, expires_at = ? FROM common.users u WHERE u.id = s.user_id",
                    Timestamp.from(NOW.plusSeconds(60)));
        }
    }

    // ----- late, slow and failing -----

    @Test
    void anAlertThatWouldComeTooLateIsNotSent() {
        phone("ravi@acme.example.test", RAVI_PHONE);
        UUID lead = leadOf(RAVI);
        TenantContext.runAs(TENANT, () -> {
            jobs.enqueue(PushJob.TYPE, new PushJob.Payload("lead.assigned", RAVI, lead.toString(), NOW.minus(Duration.ofMinutes(5))));
            jobs.enqueue(PushJob.TYPE, new PushJob.Payload("lead.sla_warning", RAVI, lead.toString(), NOW.minus(Duration.ofMinutes(1))));
        });
        assertThat(sent()).isEmpty();
        assertThat(jobStatuses("acmedata", PushJob.TYPE)).containsExactly("DONE", "DONE");

        TenantContext.runAs(TENANT, () -> jobs.enqueue(PushJob.TYPE, new PushJob.Payload("lead.assigned", RAVI, lead.toString(), NOW.minus(Duration.ofMinutes(4)))));
        assertThat(sent()).singleElement().satisfies(m -> assertThat(m.path("ttl").asInt()).isEqualTo(60));
    }

    @Test
    void aFailureAtExpoIsTriedThreeTimesAndRaisesNoAlert() {
        phone("ravi@acme.example.test", RAVI_PHONE);
        publish(LiveEvent.toRep(TENANT, RAVI, "lead.assigned", Map.of("dealId", leadOf(RAVI))));
        FakeExpo.answer(503, "{\"errors\":[{\"code\":\"X\",\"message\":\"" + RAVI_PHONE + "\"}]}");

        for (int attempt = 1; attempt <= 2; attempt++) {
            assertThat(runPushJobs()).isEqualTo(1);
            assertThat(jobStatuses("acmedata", PushJob.TYPE)).containsExactly("QUEUED");
            // The next try waits, but comes within the lead's five minutes
            assertThat(jdbc.queryForObject("SELECT extract(epoch FROM run_after - now()) FROM acmedata.job", Double.class)).isBetween(20.0, 121.0);
            assertThat(jdbc.queryForObject("SELECT last_error FROM acmedata.job", String.class)).isEqualTo("Expo answered 503");
            makeDue(PushJob.TYPE);
        }
        assertThat(runPushJobs()).isEqualTo(1);

        assertThat(FakeExpo.calls()).hasSize(3);
        assertThat(jobStatuses("acmedata", PushJob.TYPE)).containsExactly("DONE");
        assertThat(TenantContext.callAs(TENANT, () -> deadJobs.alertNewDeadJobs(NOW))).isZero();
    }

    @Test
    void aRequestExpoRefusesIsNotTriedAgain() {
        phone("ravi@acme.example.test", RAVI_PHONE);
        int calls = 0;
        // 401: our access token is wrong
        for (int status : new int[]{400, 401}) {
            publish(LiveEvent.toRep(TENANT, RAVI, "lead.assigned", Map.of("dealId", leadOf(RAVI))));
            FakeExpo.answer(status, "{\"errors\":[{\"message\":\"" + RAVI_PHONE + " is wrong\"}]}");
            runAllPushJobs();
            assertThat(FakeExpo.calls()).as("%s", status).hasSize(++calls);
            assertThat(jobStatuses("acmedata", PushJob.TYPE)).containsOnly("DONE");
        }
    }

    @Test
    void aSlowExpoHoldsAThreadForASecondAndOnlyTwoAtOnce() throws Exception {
        phone("ravi@acme.example.test", RAVI_PHONE);
        for (int i = 0; i < 5; i++) {
            publish(LiveEvent.toRep(TENANT, RAVI, "lead.assigned", Map.of("dealId", leadOf(RAVI))));
        }
        FakeExpo.delay(4000);

        long started = System.nanoTime();
        ExecutorService pool = Executors.newFixedThreadPool(5);
        for (int i = 0; i < 5; i++) {
            pool.submit(this::runPushJobs);
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(20, TimeUnit.SECONDS)).isTrue();

        // Two calls gave up after the timeout of one second and will try again. The other three jobs did not wait for a place: they
        // went back to the queue with their first event time and no try used.
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(3500));
        assertThat(FakeExpo.calls()).hasSize(2);
        assertThat(jdbc.queryForList("SELECT DISTINCT last_error FROM acmedata.job WHERE last_error IS NOT NULL", String.class))
                .containsExactly("Expo did not answer");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.job WHERE status = 'QUEUED' AND attempts = 1", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.job WHERE status = 'QUEUED' AND attempts = 0", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT payload->>'at') FROM acmedata.job", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.job", Integer.class)).as("the same rows").isEqualTo(5);

        FakeExpo.answerNormally();
        makeDue(PushJob.TYPE);
        assertThat(sent().stream().map(m -> m.path("tag").asText()).distinct()).hasSize(5);
        assertThat(jobStatuses("acmedata", PushJob.TYPE)).containsOnly("DONE");
    }

    /** However often it finds every place taken: no new row, and no try used */
    @Test
    void aJobThatFindsNoPlaceWaitsInItsOwnRowAsOftenAsItTakes() throws Exception {
        phone("ravi@acme.example.test", RAVI_PHONE);
        for (int i = 0; i < 2; i++) {
            publish(LiveEvent.toRep(TENANT, RAVI, "lead.assigned", Map.of("dealId", leadOf(RAVI))));
        }
        FakeExpo.delay(4000);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        pool.submit(this::runPushJobs);
        pool.submit(this::runPushJobs);
        for (int i = 0; i < 100 && FakeExpo.calls().size() < 2; i++) {
            Thread.sleep(10);
        }
        assertThat(FakeExpo.calls()).as("both places are taken").hasSize(2);
        UUID[] waiting = new UUID[2];
        TenantContext.runAs(TENANT, () -> {
            waiting[0] = jobs.enqueue(PushJob.TYPE, new PushJob.Payload("lead.assigned", RAVI, leadOf(RAVI).toString(), NOW), null, 3);
            waiting[1] = jobs.enqueue(PushReceiptJob.TYPE, new PushReceiptJob.Payload(Map.of("ticket-9", UUID.randomUUID()), NOW), null, 3);
        });
        for (int i = 0; i < 4; i++) {
            assertThat(runPushJobs() + runPushJobs()).isEqualTo(2);
            assertThat(jdbc.queryForList("SELECT status || attempts || (locked_by IS NULL) || (run_after > now()) FROM acmedata.job WHERE job_id IN (?, ?)",
                    String.class, waiting[0], waiting[1])).containsExactly("QUEUED0truetrue", "QUEUED0truetrue");
            jdbc.update("UPDATE acmedata.job SET run_after = now() WHERE job_id IN (?, ?)", waiting[0], waiting[1]);
        }
        assertThat(FakeExpo.calls()).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.job", Integer.class)).isEqualTo(4);
        pool.shutdown();
        assertThat(pool.awaitTermination(20, TimeUnit.SECONDS)).isTrue();

        FakeExpo.answerNormally();
        runAllPushJobs();
        assertThat(jdbc.queryForList("SELECT status || attempts FROM acmedata.job WHERE job_id IN (?, ?)", String.class, waiting[0], waiting[1]))
                .containsExactly("DONE1", "DONE1");
    }

    @Test
    void onePhoneExpoCantTakeDoesNotCostTheOthersTheirAlert() {
        SignedInPhone manager = phone("manager@acme.example.test", MANAGER_PHONE);
        SignedInPhone second = phone("manager@acme.example.test", "ExponentPushToken[manager-2]");
        FakeExpo.refuseRequestsWith(MANAGER_PHONE);

        publish(LiveEvent.toManagers(TENANT, "alert.created", Map.of("type", "QUEUE_WAIT")));
        assertThat(runPushJobs()).isEqualTo(1);

        assertThat(FakeExpo.calls()).extracting(c -> c.body().size()).containsExactly(2, 1, 1);
        assertThat(jobStatuses("acmedata", PushJob.TYPE)).containsExactly("DONE");
        assertThat(jdbc.queryForObject("SELECT payload->'sessions'->>'ticket-1' FROM acmedata.job WHERE job_type = ?", String.class, PushReceiptJob.TYPE))
                .isEqualTo(second.session().toString());
        assertThat(pushTokenOf(manager)).as("it may be right again tomorrow").isEqualTo(MANAGER_PHONE);

        // Any other failure concerns all of them: no request for each phone
        for (int status : new int[]{401, 503}) {
            noPhonesJobs();
            FakeExpo.answer(status, "{}");
            publish(LiveEvent.toManagers(TENANT, "alert.created", Map.of("type", "QUEUE_WAIT")));
            assertThat(runPushJobs()).isEqualTo(1);
            assertThat(FakeExpo.calls()).as("%s", status).hasSize(1);
        }
    }

    private void noPhonesJobs() {
        jdbc.update("DELETE FROM acmedata.job");
        FakeExpo.reset();
    }

    // ----- phones that are gone -----

    @Test
    void aPhoneExpoNoLongerKnowsIsForgottenAndTheLastOneEndsTheAvailability() {
        SignedInPhone old = phone("ravi@acme.example.test", RAVI_PHONE);
        SignedInPhone current = phone("ravi@acme.example.test", "ExponentPushToken[ravi-2]");
        jdbc.update("UPDATE acmedata.rep_profile SET available_until = ? WHERE user_id = ?", Timestamp.from(NOW.plusSeconds(3600)), RAVI);

        FakeExpo.refuse(RAVI_PHONE, "DeviceNotRegistered");
        publish(LiveEvent.toRep(TENANT, RAVI, "lead.assigned", Map.of("dealId", leadOf(RAVI))));
        assertThat(sent()).hasSize(2);
        assertThat(pushTokenOf(old)).isNull();
        assertThat(pushTokenOf(current)).isNotNull();
        assertThat(availableUntil()).isNotNull();

        FakeExpo.refuse("ExponentPushToken[ravi-2]", "DeviceNotRegistered");
        publish(LiveEvent.toRep(TENANT, RAVI, "lead.assigned", Map.of("dealId", leadOf(RAVI))));
        runAllPushJobs();
        assertThat(pushTokenOf(current)).isNull();
        assertThat(availableUntil()).isNull();
        // Forgotten is not signed out
        assertThat(jdbc.queryForObject("SELECT count(*) FROM common.mobile_session WHERE revoked_at IS NULL", Integer.class)).isEqualTo(2);
    }

    @Test
    void anotherErrorKeepsThePhone() {
        SignedInPhone phone = phone("ravi@acme.example.test", RAVI_PHONE);
        FakeExpo.refuse(RAVI_PHONE, "MessageRateExceeded");
        publish(LiveEvent.toRep(TENANT, RAVI, "lead.assigned", Map.of("dealId", leadOf(RAVI))));
        runAllPushJobs();
        assertThat(pushTokenOf(phone)).isEqualTo(RAVI_PHONE);
        assertThat(jobStatuses("acmedata", PushReceiptJob.TYPE)).isEmpty();
    }

    @Test
    void theReceiptIsReadAQuarterOfAnHourLaterAndForgetsOnlyThePhoneItWasSentTo() {
        SignedInPhone gone = phone("ravi@acme.example.test", RAVI_PHONE);
        jdbc.update("UPDATE acmedata.rep_profile SET available_until = ? WHERE user_id = ?", Timestamp.from(NOW.plusSeconds(3600)), RAVI);
        publish(LiveEvent.toRep(TENANT, RAVI, "lead.assigned", Map.of("dealId", leadOf(RAVI))));
        publish(LiveEvent.toRep(TENANT, RAVI, "lead.assigned", Map.of("dealId", leadOf(RAVI))));
        runAllPushJobs();
        assertThat(jobStatuses("acmedata", PushReceiptJob.TYPE)).containsExactly("QUEUED", "QUEUED");
        assertThat(jdbc.queryForObject("SELECT min(extract(epoch FROM run_after - now())) FROM acmedata.job WHERE job_type = ?", Double.class,
                PushReceiptJob.TYPE)).isBetween(800.0, 900.0);
        assertThat(jdbc.queryForList("SELECT payload::text FROM acmedata.job", String.class).toString()).doesNotContain("ExponentPushToken");

        // Meanwhile the app was installed again and has saved a new token: the old one's receipt says nothing about it
        FakeExpo.failReceipt("ticket-1", "DeviceNotRegistered");
        jdbc.update("UPDATE common.mobile_session SET push_token_at = ? WHERE id = ?", Timestamp.from(NOW.plusSeconds(5)), gone.session());
        jdbc.update("UPDATE acmedata.job SET run_after = now() WHERE job_type = ? AND payload::text LIKE '%ticket-1\"%'", PushReceiptJob.TYPE);
        runAllPushJobs();
        assertThat(FakeExpo.calls()).last().satisfies(c -> assertThat(c.path()).isEqualTo("/push/getReceipts"));
        assertThat(pushTokenOf(gone)).isEqualTo(RAVI_PHONE);

        FakeExpo.failReceipt("ticket-2", "DeviceNotRegistered");
        jdbc.update("UPDATE common.mobile_session SET push_token_at = ? WHERE id = ?", Timestamp.from(NOW), gone.session());
        makeDue(PushReceiptJob.TYPE);
        runAllPushJobs();
        assertThat(pushTokenOf(gone)).isNull();
        assertThat(availableUntil()).isNull();
    }

    private Timestamp availableUntil() {
        return jdbc.queryForObject("SELECT available_until FROM acmedata.rep_profile WHERE user_id = ?", Timestamp.class, RAVI);
    }
}
