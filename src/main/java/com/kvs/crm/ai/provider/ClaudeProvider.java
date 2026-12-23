package com.kvs.crm.ai.provider;

import com.anthropic.bedrock.backends.BedrockBackend;
import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.errors.AnthropicException;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.JsonOutputFormat;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlockParam;
import com.kvs.crm.ai.provider.AiCallException.Code;
import com.kvs.crm.ai.provider.AiPrompt.Role;
import com.kvs.crm.ai.provider.AiRawAnswer.Stop;
import com.kvs.crm.ai.provider.AiRawAnswer.Usage;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.regions.Region;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Claude through Anthropic's Java SDK: on Amazon Bedrock in Mumbai (the route that processes inside India), or Anthropic's own
 * API. Both take the same request.
 */
@Component
class ClaudeProvider implements AiProvider {

    /** Thinking counts towards this, so a small limit would cut replies; the prompt sets the length */
    private static final long MAX_TOKENS = 16_000;
    private static final int MAX_CLIENTS = 50;
    private static final String ANTHROPIC_URL = "https://api.anthropic.com";
    /** Requests always enter Bedrock in India. With an "in." model id they also stay there. */
    private static final Region BEDROCK_REGION = Region.AP_SOUTH_1;

    private final AiProperties props;
    /** One client per key, least recently used dropped first. Keyed by a hash, so the map holds no key. */
    private final Map<String, AnthropicClient> clients = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, AnthropicClient> eldest) {
            return size() > MAX_CLIENTS;
        }
    };

    ClaudeProvider(AiProperties props) {
        this.props = props;
    }

    @Override
    public boolean supports(AiProviderKind kind) {
        return kind == AiProviderKind.BEDROCK || kind == AiProviderKind.ANTHROPIC;
    }

    @Override
    public AiRawAnswer generate(AiConnection connection, AiPrompt prompt) {
        try {
            return toAnswer(client(connection).messages().create(params(connection, prompt)));
        } catch (AnthropicServiceException e) {
            throw new AiCallException(AiCallException.ofStatus(e.statusCode()), "HTTP " + e.statusCode());
        } catch (AnthropicIoException e) {
            throw new AiCallException(isTimeout(e) ? Code.TIMEOUT : Code.UNAVAILABLE, null);
        } catch (AnthropicException e) {
            throw new AiCallException(Code.UNAVAILABLE, e.getClass().getSimpleName());
        }
    }

    private MessageCreateParams params(AiConnection connection, AiPrompt prompt) {
        JsonOutputFormat.Schema.Builder schema = JsonOutputFormat.Schema.builder();
        AnswerSchema.SCHEMA.forEach((name, value) -> schema.putAdditionalProperty(name, JsonValue.from(value)));
        MessageCreateParams.Builder params = MessageCreateParams.builder()
                .model(connection.model())
                .maxTokens(MAX_TOKENS)
                .systemOfTextBlockParams(List.of(
                        TextBlockParam.builder().text(prompt.stableSystem())
                                .cacheControl(CacheControlEphemeral.builder().build()).build(),
                        TextBlockParam.builder().text(prompt.dynamicSystem()).build()))
                .outputConfig(OutputConfig.builder()
                        .effort(OutputConfig.Effort.of(connection.effort()))
                        .format(JsonOutputFormat.builder().schema(schema.build()).build())
                        .build());
        prompt.turns().forEach(turn -> {
            if (turn.role() == Role.CUSTOMER) {
                params.addUserMessage(turn.text());
            } else {
                params.addAssistantMessage(turn.text());
            }
        });
        return params.build();
    }

    private static AiRawAnswer toAnswer(Message message) {
        var usage = message.usage();
        Usage counts = new Usage(usage.inputTokens(), usage.outputTokens(),
                usage.cacheCreationInputTokens().orElse(0L), usage.cacheReadInputTokens().orElse(0L));
        StopReason reason = message.stopReason().orElse(null);
        Stop stop = StopReason.END_TURN.equals(reason) ? Stop.DONE
                : StopReason.REFUSAL.equals(reason) ? Stop.REFUSED : Stop.INCOMPLETE;
        // A thinking block can come first, so blocks are read by type; the last text block holds the JSON
        String text = message.content().stream().flatMap(block -> block.text().stream())
                .map(block -> block.text()).reduce((earlier, last) -> last).orElse("");
        return new AiRawAnswer(stop, text, counts);
    }

    private AnthropicClient client(AiConnection connection) {
        String id = connection.kind() + ":" + sha256(connection.apiKey());
        synchronized (clients) {
            return clients.computeIfAbsent(id, k -> newClient(connection));
        }
    }

    private AnthropicClient newClient(AiConnection connection) {
        AnthropicOkHttpClient.Builder builder = AnthropicOkHttpClient.builder()
                .timeout(Duration.ofSeconds(props.timeoutSeconds()))
                .maxRetries(1);
        if (connection.kind() == AiProviderKind.BEDROCK) {
            return builder.backend(BedrockBackend.builder().apiKey(connection.apiKey()).region(BEDROCK_REGION).build()).build();
        }
        // Always set: an ANTHROPIC_BASE_URL variable on the server must not send a tenant's key somewhere else
        String url = props.anthropicBaseUrl();
        return builder.apiKey(connection.apiKey()).baseUrl(url == null || url.isBlank() ? ANTHROPIC_URL : url).build();
    }

    private static boolean isTimeout(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.io.InterruptedIOException) {
                return true;
            }
        }
        return false;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
