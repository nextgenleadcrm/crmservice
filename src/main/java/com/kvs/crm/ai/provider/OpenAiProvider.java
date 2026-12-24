package com.kvs.crm.ai.provider;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.crm.ai.provider.AiCallException.Code;
import com.kvs.crm.ai.provider.AiPrompt.Role;
import com.kvs.crm.ai.provider.AiRawAnswer.Stop;
import com.kvs.crm.ai.provider.AiRawAnswer.Usage;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * OpenAI, Google's Gemini API in its OpenAI-compatible form, and any API of the same /chat/completions shape. Not every compatible API knows a JSON schema or an effort level: when
 * a request with them is refused (HTTP 400 or 422), it is sent once more without them. The prompt asks for the same JSON, and an
 * answer that isn't that JSON becomes a handoff.
 */
@Component
class OpenAiProvider implements AiProvider {

    private static final int MAX_TOKENS = 16_000;

    private final AiProperties props;
    private final ObjectMapper json;
    private final BaseUrlGuard urls;
    /** No redirects: the key goes with the request, so it goes only to the address the admin saved */
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    OpenAiProvider(AiProperties props, ObjectMapper json, BaseUrlGuard urls) {
        this.props = props;
        this.json = json;
        this.urls = urls;
    }

    @Override
    public boolean supports(AiProviderKind kind) {
        return kind == AiProviderKind.OPENAI || kind == AiProviderKind.GEMINI || kind == AiProviderKind.OPENAI_COMPATIBLE;
    }

    @Override
    public AiRawAnswer generate(AiConnection connection, AiPrompt prompt) {
        HttpResponse<String> response = send(connection, body(connection, prompt, true));
        if (response.statusCode() == 422 || response.statusCode() == 400 && failure(response).code() != Code.INVALID_KEY) {
            response = send(connection, body(connection, prompt, false));
        }
        if (response.statusCode() / 100 != 2) {
            throw failure(response);
        }
        return toAnswer(response.body());
    }

    /**
     * OpenAI sends the same status for different problems: 401 for a wrong key and for a key of another region, 429 for too many
     * requests and for an empty account. Its error code tells them apart. Gemini answers a wrong key with a 400, wraps the error in
     * a list and has a status word in place of the code. Only the code is kept, never the message.
     */
    private AiCallException failure(HttpResponse<String> response) {
        String reason = "";
        try {
            JsonNode root = json.readTree(response.body());
            JsonNode error = (root.isArray() ? root.path(0) : root).path("error");
            reason = error.path("code").isTextual() ? error.path("code").asText() : error.path("status").asText("");
            if ("INVALID_ARGUMENT".equals(reason) && error.path("message").asText("").toLowerCase(Locale.ROOT).contains("api key")) {
                reason = "invalid_api_key";
            }
        } catch (JsonProcessingException e) {
            // Not JSON: the status alone decides
        }
        Code code = switch (reason) {
            case "incorrect_hostname" -> Code.WRONG_REGION;
            case "credit_balance_exhausted", "insufficient_quota" -> Code.NO_CREDIT;
            case "invalid_api_key" -> Code.INVALID_KEY;
            default -> AiCallException.ofStatus(response.statusCode());
        };
        return new AiCallException(code, "HTTP " + response.statusCode() + (reason.matches("[A-Za-z_]{1,40}") ? " " + reason : ""));
    }

    private Map<String, Object> body(AiConnection connection, AiPrompt prompt, boolean full) {
        List<Map<String, Object>> messages = new ArrayList<>();
        // The stable part comes first, so a provider that caches prefixes by itself can reuse it
        messages.add(Map.of("role", "system", "content", prompt.stableSystem() + "\n\n" + prompt.dynamicSystem()));
        prompt.turns().forEach(t -> messages.add(Map.of("role", t.role() == Role.CUSTOMER ? "user" : "assistant", "content", t.text())));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", connection.model());
        body.put("messages", messages);
        body.put(connection.kind() == AiProviderKind.OPENAI ? "max_completion_tokens" : "max_tokens", MAX_TOKENS);
        if (connection.kind() == AiProviderKind.OPENAI) {
            body.put("store", false);
        }
        if (full) {
            body.put("reasoning_effort", connection.effort());
            body.put("response_format", Map.of("type", "json_schema",
                    "json_schema", Map.of("name", "agent_answer", "strict", true, "schema", AnswerSchema.SCHEMA)));
        }
        return body;
    }

    private HttpResponse<String> send(AiConnection connection, Map<String, Object> body) {
        String base = connection.baseUrl() != null ? connection.baseUrl()
                : connection.kind() == AiProviderKind.GEMINI ? AiProviderKind.GEMINI_URL : AiProviderKind.OPENAI_DEFAULT_URL;
        // Checked on every call, not only on save: a name can point somewhere else later
        if (!urls.allowed(base)) {
            throw new AiCallException(Code.UNAVAILABLE, "base URL not allowed");
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/chat/completions"))
                    .timeout(Duration.ofSeconds(props.timeoutSeconds()))
                    .header("Authorization", "Bearer " + connection.apiKey())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                    .build();
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            throw new AiCallException(Code.TIMEOUT, null);
        } catch (IOException e) {
            throw new AiCallException(Code.UNAVAILABLE, e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AiCallException(Code.UNAVAILABLE, "interrupted");
        }
    }

    private AiRawAnswer toAnswer(String responseBody) {
        JsonNode root;
        try {
            root = json.readTree(responseBody);
        } catch (JsonProcessingException e) {
            throw new AiCallException(Code.BAD_REQUEST, "the response is not JSON");
        }
        JsonNode choice = root.path("choices").path(0);
        if (choice.isMissingNode()) {
            throw new AiCallException(Code.BAD_REQUEST, "the response has no choices");
        }
        JsonNode usage = root.path("usage");
        long cached = usage.path("prompt_tokens_details").path("cached_tokens").asLong(0);
        long prompt = usage.path("prompt_tokens").asLong(0);
        // An API that leaves the thinking tokens out of completion_tokens still has them in the total, and they are billed as output
        long output = Math.max(usage.path("completion_tokens").asLong(0), usage.path("total_tokens").asLong(0) - prompt);
        Usage counts = new Usage(Math.max(0, prompt - cached), output, 0, cached);
        String finish = choice.path("finish_reason").asText("");
        boolean refused = "content_filter".equals(finish) || !choice.path("message").path("refusal").asText("").isBlank();
        Stop stop = refused ? Stop.REFUSED : "stop".equals(finish) ? Stop.DONE : Stop.INCOMPLETE;
        return new AiRawAnswer(stop, choice.path("message").path("content").asText(""), counts);
    }
}
