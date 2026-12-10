package com.kvs.crm.campaign;

import com.kvs.core.messaging.JobContext;
import com.kvs.core.messaging.JobFailedException;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.campaign.job.BroadcastSendJob;
import com.kvs.crm.campaign.service.AudienceQuery.Audience;
import com.kvs.crm.campaign.service.BroadcastService;
import com.kvs.crm.campaign.service.BroadcastService.BroadcastRequest;
import com.kvs.crm.campaign.service.BroadcastStatusListener;
import com.kvs.crm.campaign.service.BroadcastTick;
import com.kvs.crm.campaign.service.MessagingTier;
import com.kvs.crm.campaign.service.SendError;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.channel.service.WhatsAppClient;
import com.kvs.crm.channel.service.WhatsAppInboundProcessor;
import com.kvs.crm.notification.service.LiveEvent;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.HttpClientErrorException;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Broadcasts, Phase 2 (docs/plans/17-broadcasts.md): sending. Meta is mocked through WhatsAppClient; the job and the
 * tick are driven by the test. The test profile allows at most 3 recipients per broadcast, so the size limit can be
 * tested (a property here would start a Spring context of its own, and its connection pool, for this class alone).
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
@RecordApplicationEvents
class BroadcastSendIT {

    static final String NUMBER = "1472233762638907";
    static final String WABA = "200000000000001";
    static final String TEMPLATE_NAME = "it_broadcast_send";

    @Autowired BroadcastService broadcasts;
    @Autowired BroadcastSendJob job;
    @Autowired BroadcastTick tick;
    @Autowired JdbcTemplate jdbc;
    @Autowired WhatsAppInboundProcessor processor;
    @Autowired com.kvs.crm.sales.service.LeadQueryService leadQueries;
    @Autowired com.kvs.crm.contact.service.ContactQueryService contactQueries;
    @Autowired ApplicationEvents liveEvents;
    @Autowired BroadcastStatusListener statuses;
    @MockBean WhatsAppClient whatsapp;
    /** Meta's messaging tier: unknown (empty) unless a test says otherwise, so the size limit of 3 applies alone */
    @MockBean MessagingTier tiers;
    /** Real, except where a test makes the business hours end in the middle of a send */
    @SpyBean BusinessHours hours;

    private final UserRef admin = new UserRef(MANAGER, "ADMIN");
    private final UserRef rep = new UserRef(RAVI, "REP");
    private final Instant now = TestClockConfig.MONDAY_11_IST;
    private final AtomicInteger wamids = new AtomicInteger();

    private UUID template;

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        removeJobs();
        tenantNumber(jdbc, NUMBER, false);
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_config SET waba_id = ? WHERE phone_number_id = ?", WABA, NUMBER);
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template WHERE name LIKE 'it_broadcast_%'");
        template = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".whatsapp_template (tenant_id, waba_id, name, language, category, "
                        + "body, variables, status, enabled) VALUES (?, ?, ?, 'en', 'MARKETING', 'Hi {{1}}, join our free health camp', "
                        + "CAST(? AS jsonb), 'APPROVED', true) RETURNING id", UUID.class, TENANT, WABA, TEMPLATE_NAME,
                "[{\"index\":1,\"source\":\"CUSTOMER_FIRST_NAME\",\"example\":\"Ravi\"}]");
        when(whatsapp.sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenAnswer(inv -> "wamid.it" + wamids.incrementAndGet());
    }

    @AfterEach
    void tearDown() {
        cleanLeads(jdbc);
        removeJobs();
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template WHERE name LIKE 'it_broadcast_%'");
    }

    @Test
    void sendingCreatesOneRowPerContactWithFrozenValuesAndSendsEachOnce() {
        UUID ravi = contactAt("Ravi Kumar");
        contactAt("Meena Shah");
        contactAt("Kiran Rao");
        UUID id = draft();

        Map<String, Object> sending = as(() -> broadcasts.send(admin, id));
        assertThat(sending.get("status")).isEqualTo("sending");
        assertThat(sending.get("totalRecipients")).isEqualTo(3);
        assertThat(jobCount()).isEqualTo(1);

        // Values are frozen when the rows are made: a later rename does not change the message
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET name = 'Changed' WHERE id = ?", ravi);
        runJob(id);

        verify(whatsapp, times(3)).sendTemplate(eq(NUMBER), anyString(), eq(TEMPLATE_NAME), eq("en"), anyList());
        verify(whatsapp).sendTemplate(eq(NUMBER), anyString(), eq(TEMPLATE_NAME), eq("en"), eq(List.of("Ravi")));
        assertThat(statusOf(id)).isEqualTo("sent");
        assertThat(rows(id, "sent")).isEqualTo(3);
        // Each send is in the contact's conversation, as a bot template, and the Inbox order is left alone
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".messages WHERE content_type = 'template' "
                + "AND sender_type = 'bot' AND message_id LIKE 'wamid.it%'", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT content_text FROM " + SCHEMA + ".messages m JOIN " + SCHEMA + ".conversations c "
                + "ON c.id = m.conversation_id WHERE c.contact_id = ? AND m.content_type = 'template'", String.class, ravi))
                .isEqualTo("Hi Ravi, join our free health camp");
        assertThat(jdbc.queryForObject("SELECT last_message_text FROM " + SCHEMA + ".conversations WHERE contact_id = ?",
                String.class, ravi)).isEqualTo("hello");
    }

    @Test
    void aJobRunAfterACrashSendsNobodyTwice() {
        contactAt("A");
        contactAt("B");
        contactAt("C");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        List<UUID> ids = jdbc.queryForList("SELECT id FROM " + SCHEMA + ".broadcast_recipient WHERE broadcast_id = ? ORDER BY id",
                UUID.class, id);
        // One row went out before the crash; one was being sent when the service stopped (claimed, no Meta id)
        jdbc.update("UPDATE " + SCHEMA + ".broadcast_recipient SET status = 'sent', message_id = 'wamid.before', sent_at = ? WHERE id = ?",
                Timestamp.from(now), ids.get(0));
        jdbc.update("UPDATE " + SCHEMA + ".broadcast_recipient SET sent_at = ? WHERE id = ?", Timestamp.from(now), ids.get(1));

        runJob(id);

        verify(whatsapp, times(1)).sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList());
        assertThat(statusOf(id)).isEqualTo("sending"); // the unconfirmed row is still open

        // Later the tick gives up on the unconfirmed row without sending it, and the broadcast is done
        as(() -> {
            tick.tick(now.plus(Duration.ofMinutes(11)));
            return null;
        });
        assertThat(jdbc.queryForObject("SELECT status || ':' || error_title FROM " + SCHEMA + ".broadcast_recipient WHERE id = ?",
                String.class, ids.get(1))).isEqualTo("failed:" + SendError.NOT_CONFIRMED);
        assertThat(statusOf(id)).isEqualTo("sent");
        verify(whatsapp, times(1)).sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList());
    }

    @Test
    void aTemplateErrorPausesTheWholeBroadcast() {
        contactAt("A");
        contactAt("B");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        when(whatsapp.sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenThrow(meta(HttpStatus.BAD_REQUEST, 132001, "Template name does not exist in the translation"));

        runJob(id);

        verify(whatsapp, times(1)).sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList());
        assertThat(statusOf(id)).isEqualTo("paused");
        assertThat(jdbc.queryForObject("SELECT paused_reason FROM " + SCHEMA + ".broadcast WHERE id = ?", String.class, id))
                .contains("132001");
        // Nobody was marked failed: both rows wait for a resume
        assertThat(rows(id, "pending")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".broadcast_recipient WHERE broadcast_id = ? "
                + "AND sent_at IS NOT NULL", Integer.class, id)).isZero();
    }

    @Test
    void anExpiredTokenPausesAndTheJobGoesDeadSoAdminsAreAlerted() {
        contactAt("A");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        when(whatsapp.sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenThrow(meta(HttpStatus.UNAUTHORIZED, 190, "Error validating access token"));

        assertThatThrownBy(() -> runJob(id)).hasCauseInstanceOf(JobFailedException.class);
        assertThat(statusOf(id)).isEqualTo("paused");
    }

    @Test
    void retryFailedSendsOnlyRowsWhoseErrorCanSucceedLater() {
        UUID notOnWhatsApp = contactAt("Not On WhatsApp");
        UUID temporary = contactAt("Temporary");
        UUID limited = contactAt("Marketing Limit");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        String notOnWhatsAppTo = digits(phoneOf(notOnWhatsApp));
        String temporaryTo = digits(phoneOf(temporary));
        when(whatsapp.sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList())).thenAnswer(inv -> {
            String to = inv.getArgument(1);
            if (to.equals(notOnWhatsAppTo)) {
                throw meta(HttpStatus.BAD_REQUEST, 131026, "Message undeliverable");
            }
            if (to.equals(temporaryTo)) {
                throw meta(HttpStatus.INTERNAL_SERVER_ERROR, 131000, "Something went wrong");
            }
            throw meta(HttpStatus.BAD_REQUEST, SendError.MARKETING_LIMIT, "Marketing limit");
        });

        runJob(id);

        assertThat(statusOf(id)).isEqualTo("sent");
        assertThat(rows(id, "failed")).isEqualTo(3);

        doReturn("wamid.retry").when(whatsapp).sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList());
        Map<String, Object> retried = as(() -> broadcasts.retryFailed(admin, id));
        assertThat(retried.get("status")).isEqualTo("sending");
        runJob(id);

        // Only the temporary failure went again (its first try, then the retry): 131026 never, and the marketing limit
        // not before 24 hours
        verify(whatsapp, times(2)).sendTemplate(anyString(), eq(temporaryTo), anyString(), anyString(), anyList());
        verify(whatsapp, times(1)).sendTemplate(anyString(), eq(notOnWhatsAppTo), anyString(), anyString(), anyList());
        verify(whatsapp, times(4)).sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList());
        assertThat(statusOf(id)).isEqualTo("sent");
        assertThat(rowStatus(id, temporary)).isEqualTo("sent");
        assertThat(rowStatus(id, notOnWhatsApp)).isEqualTo("failed");
        assertThat(rowStatus(id, limited)).isEqualTo("failed");

        assertThatThrownBy(() -> as(() -> broadcasts.retryFailed(admin, id)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("nothing_to_retry"));
    }

    @Test
    void tooFastIsTriedAgainNeverFailed() {
        UUID only = contactAt("Throttled");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        when(whatsapp.sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenThrow(meta(HttpStatus.BAD_REQUEST, 130429, "Rate limit hit"))
                .thenReturn("wamid.after-wait");

        runJob(id);

        verify(whatsapp, times(2)).sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList());
        assertThat(rowStatus(id, only)).isEqualTo("sent");
        assertThat(statusOf(id)).isEqualTo("sent");
    }

    @Test
    void aCancelledBroadcastSendsNothingMore() {
        contactAt("A");
        contactAt("B");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        as(() -> broadcasts.cancel(admin, id));

        runJob(id);

        verify(whatsapp, never()).sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList());
        assertThat(statusOf(id)).isEqualTo("cancelled");
        assertThat(rows(id, "pending")).isEqualTo(2);
    }

    @Test
    void aDueScheduledBroadcastIsStartedByTheTick() {
        contactAt("A");
        UUID id = draft();
        jdbc.update("UPDATE " + SCHEMA + ".broadcast SET status = 'scheduled', scheduled_at = ? WHERE id = ?",
                Timestamp.from(now.minus(Duration.ofMinutes(1))), id);

        as(() -> {
            tick.tick(now);
            return null;
        });

        assertThat(statusOf(id)).isEqualTo("sending");
        assertThat(jobCount()).isEqualTo(1);
    }

    @Test
    void anAudienceAboveTheLimitIsRefusedAndNothingIsCreated() {
        contactAt("A");
        contactAt("B");
        contactAt("C");
        contactAt("D");
        UUID id = draft();

        assertThatThrownBy(() -> as(() -> broadcasts.send(admin, id)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("too_many_recipients"));
        assertThat(rows(id, "pending")).isZero();
        assertThat(statusOf(id)).isEqualTo("draft");
    }

    @Test
    void onlyOneBroadcastSendsAtATime() {
        contactAt("A");
        UUID first = draft();
        as(() -> broadcasts.send(admin, first));
        // A has just been sent the first one (7-day cap), so the second needs someone else
        contactAt("B");
        UUID second = draft();

        assertThatThrownBy(() -> as(() -> broadcasts.send(admin, second)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("another_sending"));
        assertThat(statusOf(second)).isEqualTo("draft");
    }

    @Test
    void aRepCanNotSendCancelOrRetry() {
        contactAt("A");
        UUID id = draft();
        assertThatThrownBy(() -> as(() -> broadcasts.send(rep, id))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> as(() -> broadcasts.cancel(rep, id))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> as(() -> broadcasts.retryFailed(rep, id))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> as(() -> broadcasts.recipients(rep, id, null, 0, 50))).isInstanceOf(ApiException.class);
    }

    @Test
    void recipientsArePagedWithMaskedPhones() {
        contactAt("A");
        contactAt("B");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));

        Map<String, Object> page = as(() -> broadcasts.recipients(admin, id, "pending", 0, 1));

        assertThat(page.get("total")).isEqualTo(2);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) page.get("items");
        assertThat(items).hasSize(1);
        assertThat((String) items.get(0).get("phone")).contains("•••");
    }

    // ---- Phase 3: statuses, replies, progress, schedule ----

    @Test
    void metaStatusesMoveTheRowForwardNeverBack() {
        contactAt("A");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        runJob(id);
        String wamid = onlyWamid(id);

        status(wamid, "read");
        status(wamid, "delivered"); // late, out of order
        status(wamid, "failed");    // can't undo a read

        Map<String, Object> row = jdbc.queryForMap("SELECT status, delivered_at, read_at FROM " + SCHEMA
                + ".broadcast_recipient WHERE broadcast_id = ?", id);
        assertThat(row.get("status")).isEqualTo("read");
        assertThat(row.get("delivered_at")).isNotNull();
        assertThat(row.get("read_at")).isNotNull();
    }

    @Test
    void aFailedStatusAfterSendingFailsTheRowWithMetasCode() {
        contactAt("A");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        runJob(id);

        as(() -> {
            processor.status(json("{\"id\":\"" + onlyWamid(id) + "\",\"status\":\"failed\",\"errors\":[{\"code\":131026,"
                    + "\"title\":\"Message undeliverable\"}]}"));
            return null;
        });

        assertThat(jdbc.queryForObject("SELECT status || ':' || error_code FROM " + SCHEMA + ".broadcast_recipient "
                + "WHERE broadcast_id = ?", String.class, id)).isEqualTo("failed:131026");
    }

    @Test
    void aReplyWithinSevenDaysIsCreditedAndItsLeadComesFromTheBroadcast() {
        UUID customer = contactAt("Ravi Kumar");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        runJob(id);

        reply(customer, "wamid.reply1", "Yes, I want to come");

        Map<String, Object> row = jdbc.queryForMap("SELECT status, deal_id, replied_at FROM " + SCHEMA
                + ".broadcast_recipient WHERE broadcast_id = ?", id);
        assertThat(row.get("status")).isEqualTo("replied");
        assertThat(row.get("replied_at")).isNotNull();
        UUID deal = (UUID) row.get("deal_id");
        assertThat(deal).isNotNull();
        assertThat(jdbc.queryForObject("SELECT source FROM " + SCHEMA + ".deals WHERE id = ?", String.class, deal))
                .isEqualTo("broadcast:" + id);

        // A second message is not a second reply
        reply(customer, "wamid.reply2", "What time?");
        assertThat(rows(id, "replied")).isEqualTo(1);
    }

    @Test
    void theLeadTheContactAndTheCountsShowTheBroadcast() {
        UUID customer = contactAt("Ravi Kumar");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        runJob(id);
        reply(customer, "wamid.reply-links", "Yes");
        UUID deal = jdbc.queryForObject("SELECT deal_id FROM " + SCHEMA + ".broadcast_recipient WHERE broadcast_id = ?", UUID.class, id);

        Map<String, Object> lead = as(() -> leadQueries.detail(admin, deal, now));
        assertThat(lead.get("broadcast")).isEqualTo(Map.of("id", id, "name", "Health camp"));

        Map<String, Object> contact = as(() -> contactQueries.detail(admin, customer));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recent = (List<Map<String, Object>>) contact.get("broadcasts");
        assertThat(recent).extracting(b -> b.get("broadcastId")).containsExactly(id);
        assertThat(recent.get(0).get("status")).isEqualTo("replied");
        assertThat(contact).containsKey("optedOutAt");
        // The send is in the contact's template activity under the template's name
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sends = (List<Map<String, Object>>) contact.get("templateSends");
        assertThat(sends).extracting(s -> s.get("templateName")).contains(TEMPLATE_NAME);

        @SuppressWarnings("unchecked")
        Map<String, Object> counts = (Map<String, Object>) as(() -> broadcasts.get(admin, id)).get("counts");
        assertThat(counts).containsEntry("replied", 1).containsEntry("leads", 1).containsEntry("won", 0);
    }

    @Test
    void theWizardOptionsListTheNumberAndItsApprovedTemplates() {
        Map<String, Object> options = as(() -> broadcasts.options(admin));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> numbers = (List<Map<String, Object>>) options.get("numbers");
        assertThat(numbers).extracting(n -> n.get("phoneNumberId")).contains(NUMBER);
        @SuppressWarnings("unchecked")
        Map<String, List<Map<String, Object>>> byWaba = (Map<String, List<Map<String, Object>>>) options.get("templatesByWaba");
        assertThat(byWaba.get(WABA)).extracting(t -> t.get("name")).contains(TEMPLATE_NAME);
        assertThat(options.get("maxRecipients")).isEqualTo(3);
        assertThat((List<?>) options.get("branches")).isNotEmpty();
        assertThatThrownBy(() -> as(() -> broadcasts.options(rep))).isInstanceOf(ApiException.class);
    }

    @Test
    void aReplyAfterSevenDaysIsNotCredited() {
        UUID customer = contactAt("Late Replier");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        runJob(id);
        jdbc.update("UPDATE " + SCHEMA + ".broadcast_recipient SET sent_at = ? WHERE broadcast_id = ?",
                Timestamp.from(now.minus(Duration.ofDays(8))), id);

        reply(customer, "wamid.late", "Hello");

        assertThat(rows(id, "sent")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".deals WHERE contact_id = ? AND source LIKE 'broadcast:%'",
                Integer.class, customer)).isZero();
    }

    @Test
    void sendingTellsManagersHowFarItHasGot() {
        contactAt("A");
        contactAt("B");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        liveEvents.clear();

        runJob(id);

        assertThat(liveEvents.stream(LiveEvent.class).filter(e -> "broadcast.progress".equals(e.type())))
                .isNotEmpty()
                .last()
                .satisfies(e -> {
                    assertThat(e.managers()).isTrue();
                    assertThat(e.data()).containsEntry("id", id).containsEntry("sent", 2).containsEntry("pending", 0)
                            .containsEntry("status", "sent");
                });
    }

    @Test
    void aBroadcastIsScheduledForTheFutureAndStartedByTheTickThen() {
        contactAt("A");
        UUID id = draft();
        Instant later = now.plus(Duration.ofHours(2));

        assertThatThrownBy(() -> as(() -> broadcasts.schedule(admin, id, now.minus(Duration.ofMinutes(1)))))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("bad_time"));
        Map<String, Object> scheduled = as(() -> broadcasts.schedule(admin, id, later));
        assertThat(scheduled.get("status")).isEqualTo("scheduled");
        assertThat(scheduled.get("scheduledAt")).isEqualTo(later);

        as(() -> {
            tick.tick(now.plus(Duration.ofHours(1)));
            return null;
        });
        assertThat(statusOf(id)).isEqualTo("scheduled"); // not yet due
        as(() -> {
            tick.tick(later);
            return null;
        });
        assertThat(statusOf(id)).isEqualTo("sending");
    }

    @Test
    void sendNowOutsideBusinessHoursWaitsForTheOpening() {
        contactAt("A");
        UUID id = draft();
        // Sunday 11:00 IST: the dev hours are Mon-Sat
        Instant sunday = Instant.parse("2026-12-06T05:30:00Z");
        jdbc.update("UPDATE " + SCHEMA + ".broadcast SET status = 'scheduled', scheduled_at = ? WHERE id = ?",
                Timestamp.from(sunday.minus(Duration.ofMinutes(1))), id);

        as(() -> {
            tick.tick(sunday);
            return null;
        });

        assertThat(statusOf(id)).isEqualTo("scheduled"); // due, but the tick waits for business hours
    }

    // ---- Meta's messaging tier ----

    @Test
    void aBroadcastLargerThanWhatIsLeftOfTheNumbersLimitIsRefusedAndNothingIsCreated() {
        when(tiers.of(NUMBER)).thenReturn(Optional.of(new MessagingTier.Limit("TIER_TEST", 2)));
        contactAt("A");
        contactAt("B");
        contactAt("C");
        UUID id = draft();

        assertThatThrownBy(() -> as(() -> broadcasts.send(admin, id)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo("tier_limit");
                    assertThat(e.getMessage()).contains("2 more people").contains("2 a day");
                });
        assertThat(statusOf(id)).isEqualTo("draft");
        assertThat(rows(id, "pending")).isZero();
        verify(whatsapp, never()).sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList());
    }

    @Test
    void peopleAlreadyMessagedInTheLastDayUseUpTheNumbersLimit() {
        when(tiers.of(NUMBER)).thenReturn(Optional.of(new MessagingTier.Limit("TIER_TEST", 3)));
        contactAt("A");
        contactAt("B");
        UUID first = draft();
        as(() -> broadcasts.send(admin, first));
        runJob(first);
        assertThat(statusOf(first)).isEqualTo("sent");

        // 2 of 3 are used. The 7-day cap leaves out A and B, so these are new people.
        contactAt("C");
        contactAt("D");
        UUID second = draft();
        assertThatThrownBy(() -> as(() -> broadcasts.send(admin, second)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo("tier_limit");
                    assertThat(e.getMessage()).contains("1 more person");
                });
        assertThat(statusOf(second)).isEqualTo("draft");

        // One person fits what is left (D withdraws consent, so only C is in the audience)
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET consent_at = NULL WHERE name = 'D'");
        assertThat(as(() -> broadcasts.send(admin, second)).get("status")).isEqualTo("sending");
        assertThat(as(() -> broadcasts.get(admin, second)).get("totalRecipients")).isEqualTo(1);
    }

    @Test
    void sendsOlderThanADayDoNotCountAgainstTheLimit() {
        when(tiers.of(NUMBER)).thenReturn(Optional.of(new MessagingTier.Limit("TIER_TEST", 3)));
        contactAt("A");
        contactAt("B");
        UUID first = draft();
        as(() -> broadcasts.send(admin, first));
        runJob(first);
        jdbc.update("UPDATE " + SCHEMA + ".broadcast_recipient SET sent_at = ? WHERE broadcast_id = ?",
                Timestamp.from(now.minus(Duration.ofHours(25))), first);
        // The thread copies of those sends count too (any bot template does), so they are a day old as well
        jdbc.update("UPDATE " + SCHEMA + ".messages SET created_at = ? WHERE content_type = 'template'",
                Timestamp.from(now.minus(Duration.ofHours(25))));

        contactAt("C");
        contactAt("D");
        contactAt("E");
        UUID second = draft();

        assertThat(as(() -> broadcasts.send(admin, second)).get("totalRecipients")).isEqualTo(3);
    }

    @Test
    void anUnlimitedNumberAndAnUnknownTierLeaveOnlyTheSizeLimit() {
        when(tiers.of(NUMBER)).thenReturn(Optional.of(new MessagingTier.Limit("TIER_UNLIMITED", Integer.MAX_VALUE)));
        contactAt("A");
        contactAt("B");
        contactAt("C");
        contactAt("D");
        UUID id = draft();

        assertThatThrownBy(() -> as(() -> broadcasts.send(admin, id)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("too_many_recipients"));
    }

    @Test
    void thePreviewShowsTheLimitAndWhatIsLeftOfIt() {
        BroadcastRequest request = new BroadcastRequest("Health camp", template, NUMBER, Audience.any());
        assertThat(as(() -> broadcasts.preview(admin, request)).get("tier")).isNull(); // Meta can't say

        when(tiers.of(NUMBER)).thenReturn(Optional.of(new MessagingTier.Limit("TIER_250", 250)));
        @SuppressWarnings("unchecked")
        Map<String, Object> tier = (Map<String, Object>) as(() -> broadcasts.preview(admin, request)).get("tier");
        assertThat(tier).containsEntry("tier", "TIER_250").containsEntry("perDay", 250).containsEntry("left", 250);
    }

    // ---- business hours ending mid-send ----

    @Test
    void whenBusinessHoursEndMidSendTheRestWaitsForTheNextOpeningAndNobodyGetsItTwice() {
        contactAt("A");
        contactAt("B");
        contactAt("C");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        // Open for the first two messages, closed at the third
        doReturn(true, true, false).when(hours).isOpen(any(Instant.class));

        runJob(id);

        assertThat(statusOf(id)).isEqualTo("scheduled");
        assertThat(rows(id, "sent")).isEqualTo(2);
        assertThat(rows(id, "pending")).isEqualTo(1);
        verify(whatsapp, times(2)).sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList());
        org.mockito.Mockito.reset(hours);
        Instant opening = jdbc.queryForObject("SELECT scheduled_at FROM " + SCHEMA + ".broadcast WHERE id = ?", Timestamp.class, id).toInstant();
        assertThat(opening).isEqualTo(Instant.parse("2026-12-08T04:30:00Z")); // Tuesday 10:00 IST
        // Its recipients and values are fixed once it has started: the wizard can't change it
        assertThatThrownBy(() -> as(() -> broadcasts.update(admin, id, new BroadcastRequest("Renamed", template, NUMBER, Audience.any()))))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("not_editable"));

        // Before the opening the tick leaves it; at the opening it carries on with the one row it had not reached
        as(() -> {
            tick.tick(opening.minus(Duration.ofMinutes(1)));
            return null;
        });
        assertThat(statusOf(id)).isEqualTo("scheduled");
        as(() -> {
            tick.tick(opening);
            return null;
        });
        assertThat(statusOf(id)).isEqualTo("sending");
        runJob(id);

        verify(whatsapp, times(3)).sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList());
        assertThat(statusOf(id)).isEqualTo("sent");
        assertThat(rows(id, "sent")).isEqualTo(3);
    }

    @Test
    void aBatchThatStartsAfterClosingSendsNothingAndClaimsNobody() {
        contactAt("A");
        contactAt("B");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        doReturn(false).when(hours).isOpen(any(Instant.class));

        runJob(id);

        assertThat(statusOf(id)).isEqualTo("scheduled");
        verify(whatsapp, never()).sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".broadcast_recipient WHERE broadcast_id = ? "
                + "AND sent_at IS NOT NULL", Integer.class, id)).isZero();
        org.mockito.Mockito.reset(hours);
    }

    @Test
    void aWaitingBroadcastThatCanNoLongerStartIsPausedNotFailed() {
        contactAt("A");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        doReturn(false).when(hours).isOpen(any(Instant.class));
        runJob(id);
        org.mockito.Mockito.reset(hours);
        Instant opening = jdbc.queryForObject("SELECT scheduled_at FROM " + SCHEMA + ".broadcast WHERE id = ?", Timestamp.class, id).toInstant();
        // The template was switched off while it waited
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_template SET enabled = false WHERE id = ?", template);

        as(() -> {
            tick.tick(opening);
            return null;
        });

        assertThat(statusOf(id)).isEqualTo("paused");
        assertThat(rows(id, "pending")).isEqualTo(1);
    }

    // ---- a status that beats Meta's message id ----

    @Test
    void aStatusThatBeatsTheMessageIdIsAppliedWhenTheIdIsWritten() {
        contactAt("A");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        UUID row = onlyRow(id);
        // The send job has asked Meta (the row is claimed) and has not written Meta's answer yet
        jdbc.update("UPDATE " + SCHEMA + ".broadcast_recipient SET sent_at = ? WHERE id = ?", Timestamp.from(now), row);

        status("wamid.early", "delivered");
        status("wamid.early", "read");
        assertThat(waiting("wamid.early")).isEqualTo(2);
        assertThat(rowStatus(row)).isEqualTo("pending");

        as(() -> {
            statuses.recordSent(row, "wamid.early", now);
            return null;
        });

        Map<String, Object> done = jdbc.queryForMap("SELECT status, message_id, delivered_at, read_at FROM " + SCHEMA
                + ".broadcast_recipient WHERE id = ?", row);
        assertThat(done.get("status")).isEqualTo("read");
        assertThat(done.get("message_id")).isEqualTo("wamid.early");
        assertThat(done.get("delivered_at")).isNotNull();
        assertThat(done.get("read_at")).isNotNull();
        assertThat(waiting("wamid.early")).isZero();
    }

    @Test
    void aFailedStatusThatBeatsTheMessageIdFailsTheRowWithMetasCode() {
        contactAt("A");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        UUID row = onlyRow(id);
        jdbc.update("UPDATE " + SCHEMA + ".broadcast_recipient SET sent_at = ? WHERE id = ?", Timestamp.from(now), row);
        as(() -> {
            processor.status(json("{\"id\":\"wamid.early-fail\",\"status\":\"failed\",\"errors\":[{\"code\":131026,"
                    + "\"title\":\"Message undeliverable\"}]}"));
            return null;
        });

        as(() -> {
            statuses.recordSent(row, "wamid.early-fail", now);
            return null;
        });

        assertThat(jdbc.queryForObject("SELECT status || ':' || error_code || ':' || error_title FROM " + SCHEMA
                + ".broadcast_recipient WHERE id = ?", String.class, row)).isEqualTo("failed:131026:Message undeliverable");
        assertThat(waiting("wamid.early-fail")).isZero();
    }

    @Test
    void aStatusIsNotKeptWhenNoSendIsInFlightOrARowAlreadyOwnsTheId() {
        contactAt("A");
        UUID id = draft();
        as(() -> broadcasts.send(admin, id));
        runJob(id);
        String wamid = onlyWamid(id);

        status("wamid.somebody-elses", "delivered"); // a message that is not a broadcast's
        status(wamid, "read");
        status(wamid, "delivered"); // late: the row is past it, which is not a reason to keep it

        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".broadcast_status_wait", Integer.class)).isZero();
    }

    @Test
    void statusesNobodyClaimedAreDroppedAfterAnHour() {
        for (String when : List.of("old", "fresh")) {
            jdbc.update("INSERT INTO " + SCHEMA + ".broadcast_status_wait (tenant_id, message_id, status, happened_at, created_at) "
                    + "VALUES (?, ?, 'delivered', ?, ?)", TENANT, "wamid." + when, Timestamp.from(now),
                    Timestamp.from("old".equals(when) ? now.minus(Duration.ofHours(2)) : now));
        }

        // The scheduler only runs the tick for a tenant that has work, and a waiting status is work (after the last broadcast
        // has finished there is nothing else to wake it)
        assertThat(as(() -> tick.hasWork())).isTrue();
        as(() -> {
            tick.tick(now);
            return null;
        });

        assertThat(waiting("wamid.old")).isZero();
        assertThat(waiting("wamid.fresh")).isEqualTo(1);
        jdbc.update("DELETE FROM " + SCHEMA + ".broadcast_status_wait");
        assertThat(as(() -> tick.hasWork())).isFalse();
    }

    @Test
    void aScheduledBroadcastThatNeverStartedFailsWithTheReasonWhenTheLimitHasNoRoomAtItsTime() {
        when(tiers.of(NUMBER)).thenReturn(Optional.of(new MessagingTier.Limit("TIER_TEST", 2)));
        contactAt("A");
        contactAt("B");
        contactAt("C");
        UUID id = draft();
        jdbc.update("UPDATE " + SCHEMA + ".broadcast SET status = 'scheduled', scheduled_at = ? WHERE id = ?",
                Timestamp.from(now.minus(Duration.ofMinutes(1))), id);

        as(() -> {
            tick.tick(now);
            return null;
        });

        // Its audience is resolved when it starts, so it can't wait for room: it fails, and the sender makes a new one
        assertThat(statusOf(id)).isEqualTo("failed");
        assertThat(jdbc.queryForObject("SELECT paused_reason FROM " + SCHEMA + ".broadcast WHERE id = ?", String.class, id))
                .contains("2 more people");
        assertThat(rows(id, "pending")).isZero();
    }

    // ---- helpers ----

    private UUID onlyRow(UUID id) {
        return jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".broadcast_recipient WHERE broadcast_id = ?", UUID.class, id);
    }

    private String rowStatus(UUID rowId) {
        return jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".broadcast_recipient WHERE id = ?", String.class, rowId);
    }

    private int waiting(String wamid) {
        return jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".broadcast_status_wait WHERE message_id = ?", Integer.class, wamid);
    }

    private String onlyWamid(UUID id) {
        return jdbc.queryForObject("SELECT message_id FROM " + SCHEMA + ".broadcast_recipient WHERE broadcast_id = ?", String.class, id);
    }

    private void status(String wamid, String status) {
        as(() -> {
            processor.status(json("{\"id\":\"" + wamid + "\",\"status\":\"" + status + "\"}"));
            return null;
        });
    }

    private void reply(UUID contact, String wamid, String text) {
        String from = digits(phoneOf(contact));
        as(() -> {
            processor.inbound(json("{\"id\":\"" + wamid + "\",\"from\":\"" + from + "\",\"type\":\"text\",\"text\":{\"body\":\""
                    + text + "\"}}"), "Customer", NUMBER);
            return null;
        });
    }

    private static com.fasterxml.jackson.databind.JsonNode json(String text) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(text);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private UUID draft() {
        return (UUID) as(() -> broadcasts.create(admin, new BroadcastRequest("Health camp", template, NUMBER, Audience.any()))).get("id");
    }

    private UUID contactAt(String name) {
        UUID id = contact(jdbc, nextPhone(), "en");
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET name = ?, consent_at = now() WHERE id = ?", name, id);
        jdbc.update("INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, last_message_at, last_message_text) "
                + "VALUES (?, ?, ?, ?, 'hello')", TENANT, id, MAIN_BRANCH, Timestamp.from(now.minus(Duration.ofHours(1))));
        return id;
    }

    /** Runs every queued batch of the broadcast, as the worker would, until none is left */
    private void runJob(UUID id) {
        for (int guard = 0; guard < 10; guard++) {
            List<Map<String, Object>> queued = jdbc.queryForList("SELECT job_id, payload::text AS payload FROM " + SCHEMA + ".job "
                    + "WHERE job_type = ? AND status = 'QUEUED' AND payload->>'broadcastId' = ? ORDER BY created_at",
                    BroadcastSendJob.TYPE, id.toString());
            if (queued.isEmpty()) {
                return;
            }
            for (Map<String, Object> row : queued) {
                jdbc.update("UPDATE " + SCHEMA + ".job SET status = 'DONE' WHERE job_id = ?", row.get("job_id"));
                BroadcastSendJob.Payload payload = readPayload((String) row.get("payload"));
                TenantContext.callAs(TENANT, () -> {
                    try {
                        job.run(context(payload));
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    return null;
                });
            }
        }
    }

    private static BroadcastSendJob.Payload readPayload(String text) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(text, BroadcastSendJob.Payload.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static JobContext context(BroadcastSendJob.Payload payload) {
        return new JobContext() {
            public UUID jobId() { return UUID.randomUUID(); }
            public String tenantId() { return TENANT; }
            public String createdBy() { return null; }
            public int attempt() { return 1; }
            @SuppressWarnings("unchecked")
            public <T> T payload(Class<T> type) { return (T) payload; }
            public void progress(int done, int total) { }
            public void result(Object result) { }
        };
    }

    private static HttpClientErrorException meta(HttpStatus status, int code, String message) {
        String body = "{\"error\":{\"code\":" + code + ",\"message\":\"" + message + "\"}}";
        return HttpClientErrorException.create(status, status.getReasonPhrase(), HttpHeaders.EMPTY,
                body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    private String statusOf(UUID id) {
        return jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".broadcast WHERE id = ?", String.class, id);
    }

    private int rows(UUID id, String status) {
        return jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".broadcast_recipient WHERE broadcast_id = ? AND status = ?",
                Integer.class, id, status);
    }

    private String rowStatus(UUID id, UUID contact) {
        return jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".broadcast_recipient WHERE broadcast_id = ? AND contact_id = ?",
                String.class, id, contact);
    }

    private String phoneOf(UUID contact) {
        return jdbc.queryForObject("SELECT phone FROM " + SCHEMA + ".contacts WHERE id = ?", String.class, contact);
    }

    private static String digits(String phone) {
        return phone.replaceAll("[^0-9]", "");
    }

    private int jobCount() {
        return jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".job WHERE job_type = ?", Integer.class, BroadcastSendJob.TYPE);
    }

    private void removeJobs() {
        jdbc.update("DELETE FROM " + SCHEMA + ".job WHERE job_type = ?", BroadcastSendJob.TYPE);
    }

    private static <T> T as(Supplier<T> call) {
        return TenantContext.callAs(TENANT, call);
    }
}
