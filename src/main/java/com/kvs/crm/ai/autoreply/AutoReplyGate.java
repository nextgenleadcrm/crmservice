package com.kvs.crm.ai.autoreply;

import com.kvs.crm.channel.service.CoexistenceEvents;
import com.kvs.crm.ai.provider.AiProperties;
import com.kvs.crm.inbox.service.ConversationAgent;
import com.kvs.crm.routing.service.LoadCalculator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Whether a lead waits for a person, so the agent may answer (plan 21, decision 4): nobody owns it, or its owner is off shift.
 * A person who wrote in the last half hour, a running flow or bot, a pause, a closed 24-hour window, or a number that answers
 * first on the phone app all keep the agent quiet.
 */
@Component
public class AutoReplyGate {

    private static final Duration WINDOW = Duration.ofHours(24);

    /** Parameters: the oldest last_inbound_at of an open window, and since when a person's message counts */
    private static final String WAITS = "d.status = 'open' AND NOT c.ai_paused AND c.last_inbound_at > ? "
            + "AND NOT EXISTS (SELECT 1 FROM flow_run f WHERE f.contact_id = c.contact_id AND f.status = 'ACTIVE') "
            + "AND NOT EXISTS (SELECT 1 FROM bot_session b WHERE b.contact_id = c.contact_id AND b.step <> 'DONE') "
            + "AND NOT EXISTS (SELECT 1 FROM whatsapp_config w WHERE w.phone_number_id = c.phone_number_id AND w.coexistence AND w.answers_first = 'PHONE_APP') "
            + "AND NOT EXISTS (SELECT 1 FROM messages p WHERE p.conversation_id = c.id AND p.sender_type IN ('agent', 'phone_app') AND p.created_at > ? "
            + "AND NOT (p.sender_type = 'phone_app' AND " + CoexistenceEvents.AUTOMATIC + ")) ";

    /** A customer's message the agent may answer. overtaken: a newer text came, which has its own job. */
    public record Waiting(UUID messageId, String metaMessageId, UUID conversationId, UUID contactId, UUID dealId, UUID owner, int replies, boolean overtaken) {
    }

    private final JdbcTemplate jdbc;
    private final LoadCalculator loads;
    private final AiProperties props;
    private final Clock clock;

    public AutoReplyGate(JdbcTemplate jdbc, LoadCalculator loads, AiProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.loads = loads;
        this.props = props;
        this.clock = clock;
    }

    /** Empty when the agent must stay quiet. Reads the tables as they are now: it is asked again after the model has answered. */
    public Optional<Waiting> check(UUID messageId) {
        Instant now = clock.instant();
        return jdbc.query("SELECT m.id, m.message_id, c.id AS conversation_id, c.contact_id, d.id AS deal_id, d.assigned_to, c.ai_reply_count, "
                                + ConversationAgent.OVERTAKEN + " AS overtaken "
                                + "FROM messages m JOIN conversations c ON c.id = m.conversation_id JOIN deals d ON d.conversation_id = c.id "
                                + "WHERE " + WAITS + "AND m.id = ? AND m.sender_type = 'customer' AND m.content_type = 'text' "
                                + "AND c.ai_answered_message_id IS DISTINCT FROM m.id ORDER BY d.created_at DESC LIMIT 1",
                        (rs, i) -> new Waiting(rs.getObject("id", UUID.class), rs.getString("message_id"), rs.getObject("conversation_id", UUID.class),
                                rs.getObject("contact_id", UUID.class), rs.getObject("deal_id", UUID.class), rs.getObject("assigned_to", UUID.class),
                                rs.getInt("ai_reply_count"), rs.getBoolean("overtaken")),
                        openWindow(now), personSince(now), messageId)
                .stream().filter(w -> w.owner() == null || !loads.inShift(w.owner(), now)).findFirst();
    }

    /** Whether the agent would answer this lead's next message, for the banner over the conversation */
    public boolean waits(UUID dealId) {
        Instant now = clock.instant();
        return jdbc.query("SELECT d.assigned_to FROM deals d JOIN conversations c ON c.id = d.conversation_id WHERE " + WAITS + "AND d.id = ?",
                        (rs, i) -> Optional.ofNullable(rs.getObject(1, UUID.class)), openWindow(now), personSince(now), dealId)
                .stream().anyMatch(owner -> owner.isEmpty() || !loads.inShift(owner.get(), now));
    }

    private static Timestamp openWindow(Instant now) {
        return Timestamp.from(now.minus(WINDOW));
    }

    private Timestamp personSince(Instant now) {
        return Timestamp.from(now.minus(Duration.ofMinutes(props.ownerRecentReplyMinutes())));
    }
}
