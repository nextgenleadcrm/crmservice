package com.kvs.crm.ai.provider;

/** How to reach a tenant's provider, with the decrypted key. toString never shows the key. */
public record AiConnection(AiProviderKind kind, String baseUrl, String model, String effort, String apiKey) {

    @Override
    public String toString() {
        return "AiConnection[kind=" + kind + ", baseUrl=" + baseUrl + ", model=" + model + ", effort=" + effort + ", apiKey=***]";
    }
}
