package com.kvs.crm.campaign.service;

import com.kvs.core.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * What happens to a broadcast message after it is sent (docs/plans/17-broadcasts.md, Phase 3). WhatsAppInboundProcessor
 * calls these methods, so the channel package never touches campaign tables itself (architecture rule 1).
 *
 * <ul>
 *   <li>Meta's status updates move the recipient row forward by Meta's message id, never back: sent → delivered → read
 *       → replied, and failed only from pending or sent. Meta sends them out of order.</li>
 *   <li>A customer's message within 7 days of a broadcast is its reply: the latest such row becomes {@code replied} and
 *       keeps the lead it opened or reused, and a lead it opens has the source {@code broadcast:<id>}.</li>
 *   <li>A status can arrive before the send job has written Meta's message id on the row (the id is only known once Meta
 *       answers the send). {@link #onStatus} then keeps it in {@code broadcast_status_wait}, and {@link #recordSent}
 *       applies it when the id is written, so a delivered, read or failed status is never lost.</li>
 * </ul>
 */
@Service
public class BroadcastStatusListener {

    /** A reply this long after the broadcast is still credited to it */
    public static final Duration REPLY_WINDOW = Duration.ofDays(7);

    /** The lead source of a lead a broadcast reply opened */
    public static final String SOURCE_PREFIX = "broadcast:";

    /** A row claimed this recently and still without Meta's id may be one a waiting status belongs to */
    static final Duration IN_FLIGHT = Duration.ofMinutes(2);

    /** A status that no row claimed within this long is dropped (a send takes seconds; the tick removes them) */
    static final Duration WAIT_KEEP = Duration.ofHours(1);

    /** The statuses that change a recipient row. "sent" is what the send job already wrote. */
    private static final Set<String> FOLLOWED = Set.of("failed", "delivered", "read");

    /** The recipient row a reply is credited to */
    public record Reply(UUID recipientId, UUID broadcastId) {
        public String source() {
            return SOURCE_PREFIX + broadcastId;
        }
    }

    private record Waiting(String status, Instant at, Integer errorCode, String errorTitle) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public BroadcastStatusListener(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Applies one Meta status ("sent", "delivered", "read", "failed") to the recipient row with that message id, if any.
     * A status for a message no row owns yet is kept when a send is in flight, for {@link #recordSent}.
     */
    @Transactional
    public void onStatus(String messageId, String status, Instant at, Integer errorCode, String errorTitle) {
        if (messageId == null || status == null || !FOLLOWED.contains(status)) {
            return;
        }
        if (apply(messageId, status, at, errorCode, errorTitle) > 0) {
            return;
        }
        // Nothing matched. With no send in flight (the usual case: any message that is not a broadcast's) there is nothing to
        // wait for; one more try covers a recordSent that committed just after the first. A row leaves "in flight" only when
        // recordSent commits, so a status that sees none in flight and still matches nothing is not a broadcast's.
        if (!sendInFlight()) {
            apply(messageId, status, at, errorCode, errorTitle);
            return;
        }
        // A send is in flight. Take the lock recordSent takes for this id, then look again: either recordSent has written the
        // id by now (the second try matches), or it waits for this transaction and finds the status kept below.
        lock(messageId);
        if (apply(messageId, status, at, errorCode, errorTitle) > 0 || ownsRow(messageId)) {
            return; // a row owns the id and is already past this status
        }
        jdbc.update("INSERT INTO broadcast_status_wait (tenant_id, message_id, status, error_code, error_title, happened_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)", tenant(), messageId, status, errorCode, clip(errorTitle), Timestamp.from(at));
    }

    /**
     * Writes Meta's message id on the row the send job claimed, marks it sent, and applies the statuses that came before
     * the id was written. One transaction under the same lock as {@link #onStatus}, so no status falls between the two.
     */
    @Transactional
    public void recordSent(UUID recipientId, String messageId, Instant now) {
        lock(messageId);
        jdbc.update("UPDATE broadcast_recipient SET status = 'sent', message_id = ?, sent_at = ? WHERE id = ?",
                messageId, Timestamp.from(now), recipientId);
        List<Waiting> waiting = jdbc.query("SELECT status, happened_at, error_code, error_title FROM broadcast_status_wait "
                        + "WHERE message_id = ? ORDER BY happened_at, created_at",
                (rs, i) -> new Waiting(rs.getString("status"), rs.getTimestamp("happened_at").toInstant(),
                        (Integer) rs.getObject("error_code"), rs.getString("error_title")), messageId);
        for (Waiting w : waiting) {
            apply(messageId, w.status(), w.at(), w.errorCode(), w.errorTitle());
        }
        if (!waiting.isEmpty()) {
            jdbc.update("DELETE FROM broadcast_status_wait WHERE message_id = ?", messageId);
        }
    }

    /** Drops waiting statuses nobody claimed in an hour: they belong to messages this tenant never sent as a broadcast */
    public int purgeWaiting(Instant now) {
        return jdbc.update("DELETE FROM broadcast_status_wait WHERE created_at < ?", Timestamp.from(now.minus(WAIT_KEEP)));
    }

    /** The row count the status changed: 0 when no row has the id or the row is already past this status */
    private int apply(String messageId, String status, Instant at, Integer errorCode, String errorTitle) {
        Timestamp when = Timestamp.from(at);
        return switch (status) {
            case "failed" -> jdbc.update("UPDATE broadcast_recipient SET status = 'failed', error_code = ?, error_title = ? "
                    + "WHERE message_id = ? AND status IN ('pending', 'sent')", errorCode, clip(errorTitle), messageId);
            case "delivered" -> jdbc.update("UPDATE broadcast_recipient SET status = 'delivered', delivered_at = COALESCE(delivered_at, ?) "
                    + "WHERE message_id = ? AND status IN ('pending', 'sent')", when, messageId);
            // Read means delivered too, even when the delivered update has not come yet
            case "read" -> jdbc.update("UPDATE broadcast_recipient SET status = 'read', read_at = COALESCE(read_at, ?), "
                    + "delivered_at = COALESCE(delivered_at, ?) WHERE message_id = ? AND status IN ('pending', 'sent', 'delivered')",
                    when, when, messageId);
            default -> 0;
        };
    }

    /** Per message id: a status and the write of the same id take turns (advisory locks are database-wide, so the id is the key) */
    private void lock(String messageId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> null, "broadcast-status:" + messageId);
    }

    private boolean ownsRow(String messageId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM broadcast_recipient WHERE message_id = ?)",
                Boolean.class, messageId));
    }

    /** A row is claimed (sent_at set) and Meta's id is not written yet: the send job is between asking Meta and writing the answer */
    private boolean sendInFlight() {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM broadcast_recipient WHERE status = 'pending' "
                + "AND message_id IS NULL AND sent_at > ?)", Boolean.class, Timestamp.from(clock.instant().minus(IN_FLIGHT))));
    }

    /**
     * The broadcast this customer message answers: the contact's latest row sent in the last 7 days and not yet answered,
     * or empty. Failed rows never reached the customer, so they are not credited.
     */
    public Optional<Reply> replyTo(UUID contactId, Instant now) {
        List<Reply> rows = jdbc.query("SELECT id, broadcast_id FROM broadcast_recipient WHERE contact_id = ? "
                        + "AND status IN ('sent', 'delivered', 'read') AND sent_at > ? ORDER BY sent_at DESC LIMIT 1",
                (rs, i) -> new Reply(rs.getObject("id", UUID.class), rs.getObject("broadcast_id", UUID.class)),
                contactId, Timestamp.from(now.minus(REPLY_WINDOW)));
        return rows.stream().findFirst();
    }

    /** Marks the row replied, with the lead the reply opened or reused. A reply also means it was delivered and read. */
    public void credit(Reply reply, UUID dealId, Instant at) {
        Timestamp when = Timestamp.from(at);
        jdbc.update("UPDATE broadcast_recipient SET status = 'replied', replied_at = COALESCE(replied_at, ?), deal_id = ?, "
                        + "delivered_at = COALESCE(delivered_at, ?), read_at = COALESCE(read_at, ?) "
                        + "WHERE id = ? AND status IN ('sent', 'delivered', 'read')",
                when, dealId, when, when, reply.recipientId());
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }

    private static String clip(String s) {
        return s == null || s.length() <= 300 ? s : s.substring(0, 300);
    }
}
