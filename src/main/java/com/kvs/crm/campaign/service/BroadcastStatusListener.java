package com.kvs.crm.campaign.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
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
 * </ul>
 */
@Service
public class BroadcastStatusListener {

    /** A reply this long after the broadcast is still credited to it */
    public static final Duration REPLY_WINDOW = Duration.ofDays(7);

    /** The lead source of a lead a broadcast reply opened */
    public static final String SOURCE_PREFIX = "broadcast:";

    /** The recipient row a reply is credited to */
    public record Reply(UUID recipientId, UUID broadcastId) {
        public String source() {
            return SOURCE_PREFIX + broadcastId;
        }
    }

    private final JdbcTemplate jdbc;

    public BroadcastStatusListener(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Applies one Meta status ("sent", "delivered", "read", "failed") to the recipient row with that message id, if any */
    public void onStatus(String messageId, String status, Instant at, Integer errorCode, String errorTitle) {
        if (messageId == null || status == null) {
            return;
        }
        Timestamp when = Timestamp.from(at);
        switch (status) {
            case "failed" -> jdbc.update("UPDATE broadcast_recipient SET status = 'failed', error_code = ?, error_title = ? "
                    + "WHERE message_id = ? AND status IN ('pending', 'sent')", errorCode, clip(errorTitle), messageId);
            case "delivered" -> jdbc.update("UPDATE broadcast_recipient SET status = 'delivered', delivered_at = COALESCE(delivered_at, ?) "
                    + "WHERE message_id = ? AND status IN ('pending', 'sent')", when, messageId);
            // Read means delivered too, even when the delivered update has not come yet
            case "read" -> jdbc.update("UPDATE broadcast_recipient SET status = 'read', read_at = COALESCE(read_at, ?), "
                    + "delivered_at = COALESCE(delivered_at, ?) WHERE message_id = ? AND status IN ('pending', 'sent', 'delivered')",
                    when, when, messageId);
            default -> {
                // "sent" is what the send job already wrote; nothing to move
            }
        }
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

    private static String clip(String s) {
        return s == null || s.length() <= 300 ? s : s.substring(0, 300);
    }
}
