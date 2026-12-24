package com.kvs.crm.inbox.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * What a conversation remembers about the AI agent (plan 21, phase 4): how often it has replied, and whether it is paused. The
 * columns are not in the Conversation entity, so saving the entity never writes an old value over them.
 */
@Component
public class ConversationAgent {

    /**
     * True when the customer sent another text after message m, which has its own job. "[location message]" and the like are
     * our own words for kinds we don't support, and get no job.
     */
    public static final String OVERTAKEN = "EXISTS (SELECT 1 FROM messages n WHERE n.conversation_id = m.conversation_id AND n.sender_type = 'customer' "
            + "AND n.content_type = 'text' AND n.content_text !~ '^\\[[a-z_]+ message\\]$' AND n.created_at > m.created_at)";

    private static final String SAME_OWNER = "EXISTS (SELECT 1 FROM deals d WHERE d.conversation_id = c.id AND d.status = 'open' "
            + "AND d.assigned_to IS NOT DISTINCT FROM CAST(? AS uuid))";

    private final JdbcTemplate jdbc;

    public ConversationAgent(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A person wrote, or a new lead opened: the count starts again and a handoff is over. A manager's pause stays. */
    public void startOver(UUID conversationId) {
        jdbc.update("UPDATE conversations SET ai_reply_count = 0, ai_handoff_reason = NULL, "
                + "ai_paused = COALESCE(ai_paused_reason = 'MANAGER', false), "
                + "ai_paused_reason = CASE WHEN ai_paused_reason = 'MANAGER' THEN 'MANAGER' END "
                + "WHERE id = ? AND (ai_reply_count > 0 OR ai_paused_reason = 'HANDOFF')", conversationId);
    }

    /**
     * Takes the right to answer this message, once. False when the lead changed hands since owner was read, a newer text came,
     * the agent is paused or has used its replies, or this message was answered already: then nothing may be sent.
     */
    public boolean claim(UUID conversationId, UUID messageId, UUID owner, int maxReplies) {
        return jdbc.update("UPDATE conversations c SET ai_reply_count = ai_reply_count + 1, ai_answered_message_id = ? "
                        + "WHERE c.id = ? AND NOT c.ai_paused AND c.ai_reply_count < ? AND c.ai_answered_message_id IS DISTINCT FROM ? "
                        + "AND NOT EXISTS (SELECT 1 FROM messages m WHERE m.id = ? AND " + OVERTAKEN + ") AND " + SAME_OWNER,
                messageId, conversationId, maxReplies, messageId, messageId, text(owner)) > 0;
    }

    /** The agent gives the conversation to a person. False when it is paused already or the lead changed hands. */
    public boolean handOff(UUID conversationId, UUID owner, String reason) {
        return jdbc.update("UPDATE conversations c SET ai_paused = true, ai_paused_reason = 'HANDOFF', ai_handoff_reason = ? "
                + "WHERE c.id = ? AND NOT c.ai_paused AND " + SAME_OWNER, reason, conversationId, text(owner)) > 0;
    }

    /** A flow's AI step answered this message, so the automatic reply must not answer it again once the flow has ended */
    public void answered(UUID conversationId, UUID messageId) {
        jdbc.update("UPDATE conversations SET ai_answered_message_id = ? WHERE id = ?", messageId, conversationId);
    }

    public void pause(UUID conversationId) {
        jdbc.update("UPDATE conversations SET ai_paused = true, ai_paused_reason = 'MANAGER', ai_handoff_reason = NULL WHERE id = ?", conversationId);
    }

    public void resume(UUID conversationId) {
        jdbc.update("UPDATE conversations SET ai_paused = false, ai_paused_reason = NULL, ai_handoff_reason = NULL, ai_reply_count = 0 WHERE id = ?",
                conversationId);
    }

    private static String text(UUID id) {
        return id == null ? null : id.toString();
    }
}
