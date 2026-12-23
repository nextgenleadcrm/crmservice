package com.kvs.crm.ai.provider;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/** Sends a prompt to the tenant's provider. Logs counts and times only, never the text or the key. */
@Service
@Slf4j
public class AiGateway {

    private final List<AiProvider> providers;

    public AiGateway(List<AiProvider> providers) {
        this.providers = providers;
    }

    public AiRawAnswer generate(AiConnection connection, AiPrompt prompt) {
        AiProvider provider = providers.stream().filter(p -> p.supports(connection.kind())).findFirst()
                .orElseThrow(() -> new IllegalStateException("No AI provider for " + connection.kind()));
        long start = System.nanoTime();
        try {
            AiRawAnswer answer = provider.generate(connection, prompt);
            log.info("AI call {} {}: {} in {} ms, {}", connection.kind(), connection.model(), answer.stop(), millisSince(start), answer.usage());
            return answer;
        } catch (AiCallException e) {
            log.warn("AI call {} {} failed in {} ms: {}", connection.kind(), connection.model(), millisSince(start), e.getMessage());
            throw e;
        }
    }

    private static long millisSince(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }
}
