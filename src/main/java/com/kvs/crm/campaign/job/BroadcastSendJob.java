package com.kvs.crm.campaign.job;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.messaging.JobContext;
import com.kvs.core.messaging.JobFailedException;
import com.kvs.core.messaging.JobHandler;
import com.kvs.crm.campaign.service.BroadcastService;
import com.kvs.crm.campaign.service.BroadcastStatusListener;
import com.kvs.crm.campaign.service.SendError;
import com.kvs.crm.channel.service.ContactMessenger;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.channel.service.TemplateService.Template;
import com.kvs.crm.routing.service.BusinessHours;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Runs campaign.broadcast-send (docs/plans/17-broadcasts.md, Phase 2): sends one batch of a broadcast, then queues the
 * next batch, or marks the broadcast sent when nothing is left. One chain of batches per broadcast, so the pace (20 a
 * second per number by default) holds without coordination between jobs.
 *
 * <p>Nobody gets a message twice. Before asking Meta, a row is claimed by setting {@code sent_at} (committed at once,
 * there is no transaction around the loop). A retried job only takes rows with no {@code sent_at}. A row claimed but
 * never answered (the service stopped mid-send) is failed as not confirmed by the tick, never sent again.
 */
@Slf4j
@Component
public class BroadcastSendJob implements JobHandler {

    public static final String TYPE = "campaign.broadcast-send";

    /** Recipients per job */
    public static final int BATCH = 200;

    /** Attempts of one job before it is DEAD; generous, because a throttled batch is tried again with back-off */
    public static final int MAX_ATTEMPTS = 10;

    /** Sends of one row while Meta says "too fast", before the job gives the batch back to the queue */
    static final int THROTTLE_TRIES = 5;

    /** Live progress (SSE broadcast.progress) at most this often while a batch sends (plan 17: every 2 seconds) */
    static final long PROGRESS_EVERY_NANOS = 2_000_000_000L;

    public record Payload(String broadcastId, long round, int seq) {
    }

    private record Row(UUID id, UUID contactId, String phone, String params) {
    }

    private enum Outcome { SENT, FAILED, STOPPED }

    private final JdbcTemplate jdbc;
    private final BroadcastService broadcasts;
    private final BroadcastStatusListener statuses;
    private final BusinessHours hours;
    private final TemplateService templates;
    private final ContactMessenger messenger;
    private final ObjectMapper json;
    private final Clock clock;
    private final int perSecond;
    private final long throttleWaitMs;

    public BroadcastSendJob(JdbcTemplate jdbc, BroadcastService broadcasts, BroadcastStatusListener statuses, BusinessHours hours,
                            TemplateService templates, ContactMessenger messenger, ObjectMapper json, Clock clock,
                            @Value("${crm.broadcast.per-second:20}") int perSecond,
                            @Value("${crm.broadcast.throttle-wait-ms:2000}") long throttleWaitMs) {
        this.jdbc = jdbc;
        this.broadcasts = broadcasts;
        this.statuses = statuses;
        this.hours = hours;
        this.templates = templates;
        this.messenger = messenger;
        this.json = json;
        this.clock = clock;
        this.perSecond = Math.max(1, perSecond);
        this.throttleWaitMs = Math.max(0, throttleWaitMs);
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public int maxAttempts() {
        return MAX_ATTEMPTS;
    }

    @Override
    public void run(JobContext job) throws Exception {
        Payload p = job.payload(Payload.class);
        UUID id = UUID.fromString(p.broadcastId());
        List<String[]> found = jdbc.query("SELECT status, template_id, phone_number_id FROM broadcast WHERE id = ?",
                (rs, i) -> new String[]{rs.getString("status"), rs.getString("template_id"), rs.getString("phone_number_id")}, id);
        if (found.isEmpty() || !"sending".equals(found.get(0)[0])) {
            return; // cancelled, paused or finished since this batch was queued
        }
        String phoneNumberId = found.get(0)[2];
        // A number that also runs in the WhatsApp Business app is paced slower (plan 29, §7)
        int rate = coexistence(phoneNumberId) ? Math.min(perSecond, COEXISTENCE_PER_SECOND) : perSecond;
        Optional<Template> template = sendable(found.get(0)[1], phoneNumberId);
        if (template.isEmpty()) {
            broadcasts.pause(id, "The template is no longer approved and enabled for this number", clock.instant());
            return;
        }

        List<Row> rows = jdbc.query("SELECT id, contact_id, phone, params::text AS params FROM broadcast_recipient "
                        + "WHERE broadcast_id = ? AND status = 'pending' AND sent_at IS NULL ORDER BY created_at, id LIMIT ?",
                (rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getObject("contact_id", UUID.class), rs.getString("phone"),
                        rs.getString("params")), id, BATCH);
        long gapNanos = 1_000_000_000L / rate;
        int done = 0;
        long lastProgress = System.nanoTime();
        for (Row row : rows) {
            if (!stillSending(id)) {
                broadcasts.publishProgress(id);
                return; // cancelled mid-batch: the rest stay pending and are never sent
            }
            Instant at = clock.instant();
            if (!hours.isOpen(at)) {
                // Business hours ended while it was sending (plan 17: replies must arrive while reps are in). The rest stay
                // pending, the broadcast waits as scheduled, and the tick starts it again at the next opening.
                broadcasts.waitForOpening(id, at);
                broadcasts.publishProgress(id);
                return;
            }
            long started = System.nanoTime();
            if (claim(row.id()) && send(id, phoneNumberId, template.get(), row) == Outcome.STOPPED) {
                broadcasts.publishProgress(id);
                return;
            }
            job.progress(++done, rows.size());
            if (System.nanoTime() - lastProgress >= PROGRESS_EVERY_NANOS) {
                broadcasts.publishProgress(id);
                lastProgress = System.nanoTime();
            }
            long wait = gapNanos - (System.nanoTime() - started);
            if (wait > 0) {
                Thread.sleep(wait / 1_000_000L, (int) (wait % 1_000_000L));
            }
        }

        Integer left = jdbc.queryForObject("SELECT count(*) FROM broadcast_recipient WHERE broadcast_id = ? AND status = 'pending' "
                + "AND sent_at IS NULL", Integer.class, id);
        if (left != null && left > 0) {
            broadcasts.queue(id, p.round(), p.seq() + 1);
        } else {
            broadcasts.finishIfDone(id, clock.instant());
        }
        broadcasts.publishProgress(id);
    }

    /** Sends one row, waiting and trying again while Meta says it is too fast */
    private Outcome send(UUID broadcastId, String phoneNumberId, Template template, Row row) throws InterruptedException {
        List<String> params = readParams(row.params());
        String shown = BroadcastService.shownText(template, params);
        for (int attempt = 1; ; attempt++) {
            try {
                String metaId = messenger.sendBroadcastTemplate(phoneNumberId, row.phone(), row.contactId(), template.name(),
                        template.language(), params, shown, clock.instant());
                // Writes Meta's id and applies any status that arrived before it (a delivered or failed can beat this write)
                statuses.recordSent(row.id(), metaId, clock.instant());
                return Outcome.SENT;
            } catch (RestClientResponseException e) {
                SendError error = SendError.from(e.getStatusCode().value(), e.getResponseBodyAsString());
                switch (error.action()) {
                    case THROTTLE -> {
                        if (attempt < THROTTLE_TRIES) {
                            Thread.sleep(throttleWaitMs * attempt);
                            continue;
                        }
                        unclaim(row.id());
                        // The job is queued again with back-off; rows already sent are skipped
                        throw new JobFailedException("WhatsApp is throttling this number", true);
                    }
                    case STOP -> {
                        unclaim(row.id());
                        String reason = "WhatsApp refused the broadcast" + (error.code() == null ? "" : " (code " + error.code() + ")")
                                + (error.title() == null ? "" : ": " + error.title());
                        broadcasts.pause(broadcastId, reason, clock.instant());
                        log.warn("Broadcast {} paused: Meta code {}", broadcastId, error.code());
                        if (e.getStatusCode().value() == 401 || (error.code() != null && error.code() == 190)) {
                            // A dead token: the job goes DEAD, and the DEAD-job alert tells the admins (monitor package)
                            throw new JobFailedException(reason, false);
                        }
                        return Outcome.STOPPED;
                    }
                    default -> {
                        fail(row.id(), error.code(), error.title());
                        return Outcome.FAILED;
                    }
                }
            } catch (IllegalArgumentException e) {
                fail(row.id(), null, "no_phone");
                return Outcome.FAILED;
            } catch (IllegalStateException e) {
                // No saved token for the number, or Meta answered without an id: nothing for this row will improve alone
                unclaim(row.id());
                broadcasts.pause(broadcastId, e.getMessage(), clock.instant());
                return Outcome.STOPPED;
            }
            // Any other error (Meta not reached, a timeout) leaves the row claimed: it may have gone out. The job is tried
            // again and skips it, and the tick fails it as not confirmed.
        }
    }

    private boolean claim(UUID rowId) {
        return jdbc.update("UPDATE broadcast_recipient SET sent_at = ? WHERE id = ? AND status = 'pending' AND sent_at IS NULL",
                Timestamp.from(clock.instant()), rowId) > 0;
    }

    /** Gives a row back: Meta did not take it, so it can be sent later */
    private void unclaim(UUID rowId) {
        jdbc.update("UPDATE broadcast_recipient SET sent_at = NULL WHERE id = ? AND status = 'pending' AND message_id IS NULL", rowId);
    }

    private void fail(UUID rowId, Integer code, String title) {
        jdbc.update("UPDATE broadcast_recipient SET status = 'failed', error_code = ?, error_title = ? WHERE id = ?", code, title, rowId);
    }

    private boolean stillSending(UUID id) {
        return "sending".equals(jdbc.queryForObject("SELECT status FROM broadcast WHERE id = ?", String.class, id));
    }

    private Optional<Template> sendable(String templateId, String phoneNumberId) {
        if (templateId == null) {
            return Optional.empty();
        }
        String waba = templates.wabaOf(phoneNumberId);
        return waba == null ? Optional.empty() : templates.sendable(UUID.fromString(templateId), waba);
    }

    private List<String> readParams(String text) {
        try {
            return text == null ? List.of() : json.readValue(text, new TypeReference<List<String>>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }

    /** The most messages a second from a coexistence number (plan 29, §7) */
    static final int COEXISTENCE_PER_SECOND = 20;

    private boolean coexistence(String phoneNumberId) {
        Boolean on = jdbc.queryForObject("SELECT coalesce(bool_or(coexistence), false) FROM whatsapp_config WHERE phone_number_id = ?",
                Boolean.class, phoneNumberId);
        return Boolean.TRUE.equals(on);
    }
}
