package com.kvs.crm.notification.push;

import com.kvs.core.messaging.JobContext;
import com.kvs.core.messaging.JobHandler;
import com.kvs.crm.auth.mobile.MobileSessions;
import com.kvs.crm.auth.mobile.MobileSessions.Phone;
import com.kvs.crm.notification.push.ExpoPush.Busy;
import com.kvs.crm.notification.push.ExpoPush.Ticket;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Runs notification.push: one alert, to every phone of one user or of all managers (docs/plans/32-mobile-app.md, §5.3). It is sent
 * only while it is useful. A repeat after a lost answer replaces the first one on the phone, by its tag.
 */
@Slf4j
@Component
public class PushJob implements JobHandler {

    public static final String TYPE = "notification.push";
    static final int MAX_ATTEMPTS = PushQueue.MAX_ATTEMPTS;
    /** Not the same wait for all: jobs that come back together only find the few places taken again (load test, docs/perf) */
    private static Duration whenBusy() {
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong(250, 1250));
    }

    /** Expo has the receipts ready about this long after a send */
    private static final Duration RECEIPTS_AFTER = Duration.ofMinutes(15);

    /**
     * userId is null for the managers; at is when it happened; messageId is the customer's last message by then, so PushListener
     * knows which messages the user was told of (null for the alerts that tell of none). Never a name, a number, a text or a push token.
     */
    public record Payload(String type, UUID userId, String dealId, Instant at, UUID messageId) {
        public Payload(String type, UUID userId, String dealId, Instant at) {
            this(type, userId, dealId, at, null);
        }
    }

    private final ExpoPush expo;
    private final PushProperties props;
    private final PushQueue queue;
    private final MobileSessions sessions;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    PushJob(ExpoPush expo, PushProperties props, PushQueue queue, MobileSessions sessions, JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.expo = expo;
        this.props = props;
        this.queue = queue;
        this.sessions = sessions;
        this.clock = clock;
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
    public void run(JobContext job) {
        try {
            send(job);
        } catch (RuntimeException e) {
            if (PushQueue.tryAgain(e, job.attempt())) {
                throw e;
            }
            log.warn("Push job {} was given up: {}", job.jobId(), PushQueue.reason(e));
        }
    }

    private void send(JobContext job) {
        Payload payload = job.payload(Payload.class);
        PushType type = PushType.of(payload.type()).orElse(null);
        Instant now = clock.instant();
        if (type == null || !props.on()) {
            return;
        }
        Duration left = Duration.between(now, payload.at().plus(type.usefulFor));
        if (left.toSeconds() < 1) {
            log.info("Push job {} ({}) came too late and was not sent", job.jobId(), type.code);
            return;
        }
        if (type == PushType.LEAD_MESSAGE && !stillWaits(payload)) {
            return;
        }
        List<Phone> phones = sessions.phones(job.tenantId(), payload.userId());
        for (int from = 0; from < phones.size(); from += ExpoPush.MAX_MESSAGES) {
            List<Phone> part = phones.subList(from, Math.min(phones.size(), from + ExpoPush.MAX_MESSAGES));
            List<Ticket> tickets;
            try {
                tickets = expo.send(part.stream().map(phone -> message(type, payload.dealId(), phone, left)).toList());
            } catch (Busy e) {
                // The same job, so the time it is useful still counts from the event
                queue.putBack(job.jobId(), whenBusy());
                return;
            }
            handle(type, part, tickets, now);
        }
    }

    /**
     * "New message" is told up to a minute after the message (PushListener), and later still when Expo is slow: not once the lead
     * is somebody else's, or a person has replied after the customer's last message. A reply by the bot or the AI agent is not one.
     */
    private boolean stillWaits(Payload payload) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM deals WHERE id = CAST(? AS uuid) AND assigned_to = ?) "
                        + "AND COALESCE((SELECT m.sender_type = 'customer' FROM messages m JOIN conversations c ON c.id = m.conversation_id "
                        + "JOIN deals d ON d.contact_id = c.contact_id WHERE d.id = CAST(? AS uuid) AND m.sender_type IN ('customer', 'agent', 'phone_app') "
                        + "ORDER BY m.created_at DESC LIMIT 1), true)",
                Boolean.class, payload.dealId(), payload.userId(), payload.dealId()));
    }

    private static Map<String, Object> message(PushType type, String dealId, Phone phone, Duration left) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("type", type.code);
        data.put("url", type.url(dealId));
        if (dealId != null) {
            data.put("dealId", dealId);
        }
        data.put("userId", phone.userId().toString());
        String tag = dealId == null ? type.code : type.code + ":" + dealId;

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("to", phone.pushToken());
        message.put("title", type.title);
        message.put("body", type.body);
        message.put("data", data);
        message.put("channelId", type.channel);
        message.put("sound", "default");
        message.put("priority", type.urgent ? "high" : "default");
        message.put("ttl", left.toSeconds());
        message.put("tag", tag);          // Android: a newer alert replaces the one on the screen
        message.put("collapseId", tag);   // iPhone: the same; both: while it waits for the phone
        return message;
    }

    private void handle(PushType type, List<Phone> phones, List<Ticket> tickets, Instant sentAt) {
        Map<String, UUID> sent = new LinkedHashMap<>();
        for (int i = 0; i < phones.size(); i++) {
            Ticket ticket = tickets.get(i);
            UUID session = phones.get(i).sessionId();
            if (ticket.id() != null) {
                sent.put(ticket.id(), session);
            } else if (ExpoPush.DEVICE_NOT_REGISTERED.equals(ticket.error())) {
                sessions.forgetPhone(session, sentAt);
            } else {
                log.warn("Expo refused a push ({}) for session {}: {}", type.code, session, ticket.error());
            }
        }
        if (!sent.isEmpty()) {
            queue.later(PushReceiptJob.TYPE, new PushReceiptJob.Payload(sent, sentAt), RECEIPTS_AFTER);
        }
    }
}
