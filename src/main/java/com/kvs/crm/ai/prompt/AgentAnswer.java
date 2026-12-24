package com.kvs.crm.ai.prompt;

/**
 * What the agent does with one message, after our own checks. {@code reply} is what the customer would get: the model's text
 * for REPLY, the hospital's fixed text for EMERGENCY, null for HANDOFF
 * (an automatic reply then sends the handover text). {@code done} says that the customer has no
 * more questions; only a flow step asks the model for it.
 */
public record AgentAnswer(Action action, String reply, String reason, String language, Outcome outcome, boolean done) {

    public AgentAnswer(Action action, String reply, String reason, String language, Outcome outcome) {
        this(action, reply, reason, language, outcome, false);
    }

    public enum Action { REPLY, HANDOFF, EMERGENCY }

    /** How the call ended; UNUSABLE is an answer that was cut off or was not the JSON we asked for */
    public enum Outcome { REPLIED, HANDOFF, EMERGENCY, REFUSED, UNUSABLE }

    @Override
    public String toString() {
        return "AgentAnswer[" + action + ", " + reason + ", " + language + ", " + outcome + "]";
    }
}
