package com.kvs.crm.notification.push;

import com.kvs.core.messaging.JobQueue;
import com.kvs.crm.auth.mobile.MobileSessions;
import com.kvs.crm.notification.service.LiveEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Turns the live events into notification.push jobs (docs/plans/32-mobile-app.md, §5.3), so the places that publish them know
 * nothing about phones.
 *
 * <p>A plain {@code @EventListener}: it runs inside publishEvent, and JobQueue.enqueue writes with the publisher's own connection. In
 * a transaction the job is therefore kept exactly when the change is (no push for a rolled-back lead, none lost when the service
 * stops right after the commit); outside one it is written at once. {@code @TransactionalEventListener(BEFORE_COMMIT)} gives the
 * same for most events, but never runs for one that is published by another before-commit listener. LiveHub, which can't be rolled
 * back, still waits for the commit.</p>
 */
@Component
public class PushListener {

    private final PushProperties props;
    private final MobileSessions sessions;
    private final JobQueue jobs;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public PushListener(PushProperties props, MobileSessions sessions, JobQueue jobs, JdbcTemplate jdbc, Clock clock) {
        this.props = props;
        this.sessions = sessions;
        this.jobs = jobs;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @EventListener
    public void onEvent(LiveEvent event) {
        if (!props.on()) {
            return;
        }
        PushType type = typeOf(event);
        // An alert is for the managers; everything else is for one person. Their copy of a rep's event is for the open web app only.
        UUID userId = type == PushType.ALERT_CREATED ? null : event.userId();
        if (type == null || (userId == null && type != PushType.ALERT_CREATED)) {
            return;
        }
        // A rep who hands over a lead knows it
        if (type == PushType.LEAD_REASSIGNED && userId.equals(event.data().get("by"))) {
            return;
        }
        Object deal = event.data().get("dealId");
        String dealId = deal == null ? null : deal.toString();
        if (sessions.phones(event.tenant(), userId).isEmpty()) {
            return;
        }
        List<Told> told = toldJustNow(type, userId, dealId);
        if (type == PushType.LEAD_MESSAGE) {
            onMessage(userId, dealId, told);
        } else if (told.isEmpty()) {
            enqueue(type, userId, dealId, type == PushType.LEAD_ASSIGNED ? lastMessage(dealId, false) : null);
        }
    }

    /**
     * lead.message also refreshes open screens after the AI agent's reply or a pause: only a customer's message that no alert has
     * told of is worth a push. When the last alert was less than a minute ago the push waits for the end of that minute, so the
     * last message of a burst is told too. One waiting push is enough for all the messages until it goes.
     */
    private void onMessage(UUID userId, String dealId, List<Told> told) {
        UUID message = lastMessage(dealId, true);
        if (message == null || told.stream().anyMatch(t -> message.equals(t.messageId()))) {
            return;
        }
        if (told.isEmpty()) {
            enqueue(PushType.LEAD_MESSAGE, userId, dealId, message);
            return;
        }
        // Two events of one lead at the same moment: the other one is queueing it. No waiting here, inside the publisher's transaction.
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(hashtext(?))", Boolean.class, "push-message:" + dealId + ":" + userId))) {
            return;
        }
        Optional<Told> waiting = told.stream().filter(t -> t.waiting() && t.type().equals(PushType.LEAD_MESSAGE.code)).findFirst();
        if (waiting.isPresent() && jdbc.update("UPDATE job SET payload = jsonb_set(payload, '{messageId}', to_jsonb(CAST(? AS text))) "
                + "WHERE job_id = ? AND status = 'QUEUED'", message.toString(), waiting.get().jobId()) > 0) {
            return;
        }
        UUID job = enqueue(PushType.LEAD_MESSAGE, userId, dealId, message);
        jdbc.update("UPDATE job SET run_after = CAST(? AS timestamptz) + interval '1 minute' WHERE job_id = ?", told.get(0).at(), job);
    }

    private UUID enqueue(PushType type, UUID userId, String dealId, UUID messageId) {
        return jobs.enqueue(PushJob.TYPE, new PushJob.Payload(type.code, userId, dealId, clock.instant(), messageId), null, PushJob.MAX_ATTEMPTS);
    }

    private static PushType typeOf(LiveEvent event) {
        // A manager's assignment is published twice: to the rep who lost the lead, and (with the managers) to the one who has it now,
        // for whom it is a new lead
        if ("lead.reassigned".equals(event.type()) && event.managers()) {
            return PushType.LEAD_ASSIGNED;
        }
        return PushType.of(event.type()).orElse(null);
    }

    /** A push of the last minute, or one that waits: at is when it went or will go */
    private record Told(UUID jobId, String type, UUID messageId, boolean waiting, Timestamp at) {
    }

    /**
     * At most one alert of a kind a minute, for each lead and person: customers write in several short messages, and the routing tick
     * warns twice in the last minute. "New lead" also tells of the messages the lead came with. The newest is first. The index on
     * (job_type, created_at) finds the rows; the 10 minutes leave room for one that waited or was tried again.
     */
    private List<Told> toldJustNow(PushType type, UUID userId, String dealId) {
        String also = type == PushType.LEAD_MESSAGE ? PushType.LEAD_ASSIGNED.code : type.code;
        return jdbc.query("SELECT job_id, payload->>'type' AS type, payload->>'messageId' AS message_id, status = 'QUEUED' AS waiting, run_after FROM job "
                        + "WHERE job_type = ? AND created_at > now() - interval '10 minutes' AND run_after > now() - interval '1 minute' "
                        + "AND payload->>'type' IN (?, ?) AND payload->>'userId' IS NOT DISTINCT FROM CAST(? AS text) "
                        + "AND payload->>'dealId' IS NOT DISTINCT FROM CAST(? AS text) ORDER BY run_after DESC",
                (rs, i) -> new Told(rs.getObject("job_id", UUID.class), rs.getString("type"),
                        rs.getString("message_id") == null ? null : UUID.fromString(rs.getString("message_id")), rs.getBoolean("waiting"), rs.getTimestamp("run_after")),
                PushJob.TYPE, type.code, also, userId == null ? null : userId.toString(), dealId);
    }

    /** The customer's last message on the lead, or null; with justNow only one of the last minute */
    private UUID lastMessage(String dealId, boolean justNow) {
        return jdbc.queryForList("SELECT m.id FROM messages m JOIN conversations c ON c.id = m.conversation_id "
                        + "JOIN deals d ON d.contact_id = c.contact_id WHERE d.id = CAST(? AS uuid) AND m.sender_type = 'customer' "
                        + (justNow ? "AND m.created_at > now() - interval '1 minute' " : "") + "ORDER BY m.created_at DESC LIMIT 1", UUID.class, dealId)
                .stream().findFirst().orElse(null);
    }
}
