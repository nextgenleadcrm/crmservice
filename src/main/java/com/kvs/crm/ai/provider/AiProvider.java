package com.kvs.crm.ai.provider;

/** One way to call a model. A failed call is an {@link AiCallException}. Never call it inside a database transaction. */
interface AiProvider {

    boolean supports(AiProviderKind kind);

    AiRawAnswer generate(AiConnection connection, AiPrompt prompt);
}
