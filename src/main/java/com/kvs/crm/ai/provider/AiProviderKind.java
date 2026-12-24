package com.kvs.crm.ai.provider;

import java.net.URI;

/**
 * The AI providers a tenant can choose, and what each means for the rule that patient messages are processed inside India
 * (plan 21, decision 6).
 */
public enum AiProviderKind {

    /** Claude on Amazon Bedrock. Called in Mumbai; a model id that starts with "in." runs only in Mumbai or Hyderabad. */
    BEDROCK("in.anthropic.claude-haiku-5-5"),
    /** Anthropic's own API: processing is global or US only, so never for patient messages */
    ANTHROPIC("claude-haiku-5-5"),
    /** OpenAI's API. Its India endpoint processes this model in India for a project made in the India region. */
    OPENAI("gpt-6-luna"),
    /**
     * Google's Gemini API with an API key, called in its OpenAI-compatible form. Google doesn't say in which country it
     * processes, so never for patient messages. Gemini on Google Cloud can stay in Mumbai, but takes no plain API key.
     */
    GEMINI("gemini-3.5-flash-lite"),
    /** Any API of the OpenAI chat-completions shape, at the tenant's own address */
    OPENAI_COMPATIBLE(null);

    public static final String BEDROCK_INDIA_PREFIX = "in.";
    public static final String OPENAI_DEFAULT_URL = "https://api.openai.com/v1";
    public static final String GEMINI_HOST = "generativelanguage.googleapis.com";
    public static final String GEMINI_URL = "https://" + GEMINI_HOST + "/v1beta/openai";
    public static final String OPENAI_INDIA_HOST = "in.api.openai.com";

    /** Whether an admin may confirm that a route processes in India */
    public enum IndiaRoute {
        /** The route is one the provider documents as processing in India */
        SUPPORTED,
        /** We can't tell from the address: the admin answers for it */
        ADMIN_ATTESTS,
        /** The route is known to process outside India: it can't be confirmed */
        NOT_AVAILABLE
    }

    private final String defaultModel;

    AiProviderKind(String defaultModel) {
        this.defaultModel = defaultModel;
    }

    /** Null when the admin must type the model */
    public String defaultModel() {
        return defaultModel;
    }

    public IndiaRoute indiaRoute(String baseUrl, String model) {
        return switch (this) {
            case BEDROCK -> model != null && model.startsWith(BEDROCK_INDIA_PREFIX) ? IndiaRoute.SUPPORTED : IndiaRoute.NOT_AVAILABLE;
            case ANTHROPIC, GEMINI -> IndiaRoute.NOT_AVAILABLE;
            // OpenAI processes only this model in India; its other models are only stored there
            case OPENAI -> baseUrl != null && OPENAI_INDIA_HOST.equalsIgnoreCase(URI.create(baseUrl).getHost())
                    && OPENAI.defaultModel.equals(model) ? IndiaRoute.SUPPORTED : IndiaRoute.NOT_AVAILABLE;
            // Gemini under another name is still Gemini
            case OPENAI_COMPATIBLE -> baseUrl != null && GEMINI_HOST.equalsIgnoreCase(URI.create(baseUrl).getHost())
                    ? IndiaRoute.NOT_AVAILABLE : IndiaRoute.ADMIN_ATTESTS;
        };
    }
}
