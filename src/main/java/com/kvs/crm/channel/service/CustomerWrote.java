package com.kvs.crm.channel.service;

import java.util.UUID;

/**
 * A customer's text was stored and the flow or bot step for it has run. Published inside the inbound message's transaction, so
 * a listener that queues a job queues it exactly when the message is kept. It carries no text.
 */
public record CustomerWrote(UUID messageId, String metaMessageId) {
}
