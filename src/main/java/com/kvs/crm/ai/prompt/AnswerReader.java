package com.kvs.crm.ai.prompt;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.crm.ai.prompt.AgentAnswer.Action;
import com.kvs.crm.ai.prompt.AgentAnswer.Outcome;
import com.kvs.crm.ai.provider.AiRawAnswer;
import com.kvs.crm.ai.provider.AiRawAnswer.Stop;
import com.kvs.crm.ai.provider.AnswerSchema;
import org.springframework.stereotype.Component;

/**
 * Turns a model's raw answer into what the agent does. It fails safe: a refusal, a cut-off answer, or anything that is not
 * exactly the JSON we asked for is a handoff, never a message to the customer. The emergency text is always the hospital's own.
 */
@Component
public class AnswerReader {

    private final ObjectMapper json;

    public AnswerReader(ObjectMapper json) {
        this.json = json;
    }

    /**
     * @param firstReply the agent has not replied in this conversation yet, so its reply starts with the disclosure line
     * @param chosen     the language the customer chose, which the fixed texts follow; null for the one the model names
     */
    public AgentAnswer read(AiRawAnswer raw, AgentTexts texts, boolean firstReply, String chosen) {
        if (raw.stop() == Stop.REFUSED) {
            return handoff("other", "other", Outcome.REFUSED);
        }
        JsonNode node = raw.stop() == Stop.DONE ? parse(raw.text()) : null;
        if (node == null) {
            return handoff("other", "other", Outcome.UNUSABLE);
        }
        String language = chosen != null ? chosen : oneOf(node.path("language").asText(), AnswerSchema.LANGUAGES, "other");
        String reason = oneOf(node.path("reason").asText(), AnswerSchema.REASONS, "other");
        String reply = node.path("reply").asText("").strip();
        String slot = node.path("slot").asText("").strip();
        String text = firstReply && !reply.isEmpty() ? texts.disclosure(language) + "\n\n" + reply : reply;
        return switch (node.path("action").asText()) {
            case "emergency" -> new AgentAnswer(Action.EMERGENCY, texts.emergency(language), reason, language, Outcome.EMERGENCY);
            case "handoff" -> handoff("none".equals(reason) || AnswerSchema.DONE.equals(reason) ? "other" : reason, language, Outcome.HANDOFF);
            case "reply" -> reply.isEmpty() ? handoff("other", language, Outcome.UNUSABLE)
                    : new AgentAnswer(Action.REPLY, text, "none", language, Outcome.REPLIED, AnswerSchema.DONE.equals(reason),
                    slot.isEmpty() ? null : slot);
            // The confirmation: the server sends it only after the booking succeeds, so it must not be empty
            case "book" -> reply.isEmpty() ? handoff("booking", language, Outcome.UNUSABLE)
                    : new AgentAnswer(Action.BOOK, text, "none", language, Outcome.REPLIED, false, null);
            default -> handoff("other", language, Outcome.UNUSABLE);
        };
    }

    private static AgentAnswer handoff(String reason, String language, Outcome outcome) {
        return new AgentAnswer(Action.HANDOFF, null, reason, language, outcome);
    }

    /** The JSON object in the text. A compatible API without a JSON mode may wrap it in a code fence. */
    private JsonNode parse(String text) {
        int from = text.indexOf('{');
        int to = text.lastIndexOf('}');
        if (from < 0 || to < from) {
            return null;
        }
        try {
            JsonNode node = json.readTree(text.substring(from, to + 1));
            return node.isObject() ? node : null;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static String oneOf(String value, java.util.List<String> allowed, String fallback) {
        return allowed.contains(value) ? value : fallback;
    }
}
