package com.kvs.crm.automation.service;

import java.util.UUID;

/**
 * A flow stands at an ai_reply step and the customer wrote a text for the agent to answer. Published inside the inbound
 * message's transaction: the listener queues a job, because a model call must not run there. It carries no text.
 */
public record AgentAsked(UUID runId, String nodeKey, UUID messageId, String metaMessageId) {
}
