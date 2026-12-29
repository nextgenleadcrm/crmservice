package com.kvs.crm.ai.provider;

import java.util.List;
import java.util.Map;

/** The JSON every answer must have. The handoff signal is a field, so it can never leak into a customer's message. */
public final class AnswerSchema {

    public static final List<String> ACTIONS = List.of("reply", "handoff", "emergency", "book");
    /** With a reply: the customer has no more questions. Only the prompt of a flow step asks for it. */
    public static final String DONE = "done";
    public static final List<String> REASONS =
            List.of("none", DONE, "asked_for_human", "medical", "complaint", "not_in_knowledge", "booking", "other");
    public static final List<String> LANGUAGES = List.of("en", "hi", "ne", "other");

    /** A JSON schema both Claude's and OpenAI's strict modes accept: every field required, nothing extra */
    static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "action", Map.of("type", "string", "enum", ACTIONS),
                    "reply", Map.of("type", "string"),
                    "reason", Map.of("type", "string", "enum", REASONS),
                    "language", Map.of("type", "string", "enum", LANGUAGES),
                    "slot", Map.of("type", "string")),
            "required", List.of("action", "reply", "reason", "language", "slot"),
            "additionalProperties", false);

    private AnswerSchema() {
    }
}
