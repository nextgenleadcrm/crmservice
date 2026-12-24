package com.kvs.crm.ai.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.crm.ai.provider.AiCallException.Code;
import com.kvs.crm.ai.provider.AiPrompt.Role;
import com.kvs.crm.ai.provider.AiPrompt.Turn;
import com.kvs.crm.ai.provider.AiRawAnswer.Stop;
import com.kvs.crm.ai.provider.AiRawAnswer.Usage;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** The requests both adapters send, and how they read answers and errors, against a local fake provider. No real call. */
class AiProviderHttpTest {

    record Call(String path, String authorization, JsonNode body) {
    }

    record Reply(int status, String body, long delayMs) {
    }

    static final AiPrompt PROMPT = new AiPrompt("STABLE", "DYNAMIC",
            List.of(new Turn(Role.CUSTOMER, "one"), new Turn(Role.AGENT, "two"), new Turn(Role.CUSTOMER, "three")));

    final ObjectMapper json = new ObjectMapper();
    final List<Call> calls = Collections.synchronizedList(new ArrayList<>());
    Function<Call, Reply> answer;
    HttpServer server;
    String base;
    ClaudeProvider claude;
    OpenAiProvider openAi;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/", ex -> {
            Call call = new Call(ex.getRequestURI().getPath(), ex.getRequestHeaders().getFirst("Authorization"),
                    json.readTree(ex.getRequestBody().readAllBytes()));
            calls.add(call);
            Reply reply = answer.apply(call);
            try {
                Thread.sleep(reply.delayMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(reply.status(), body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        AiProperties props = new AiProperties(1, 20, 10, 60, 20, 30, 4, 30, true, base);
        claude = new ClaudeProvider(props);
        openAi = new OpenAiProvider(props, json, new BaseUrlGuard(props));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static AiConnection claudeConnection() {
        return new AiConnection(AiProviderKind.ANTHROPIC, null, "claude-haiku-5-5", "low", "sk-test-claude");
    }

    private AiConnection compatible() {
        return new AiConnection(AiProviderKind.OPENAI_COMPATIBLE, base + "/v1", "some-model", "low", "sk-test-other");
    }

    private static Reply claudeReply(String stop, String content) {
        return new Reply(200, """
                {"id":"msg_1","type":"message","role":"assistant","model":"claude-haiku-5-5","stop_reason":"%s","stop_sequence":null,
                 "content":%s,"usage":{"input_tokens":10,"output_tokens":20,"cache_creation_input_tokens":30,"cache_read_input_tokens":40}}"""
                .formatted(stop, content), 0);
    }

    private static Reply openAiReply(String finish, String message) {
        return new Reply(200, """
                {"choices":[{"finish_reason":"%s","message":%s}],
                 "usage":{"prompt_tokens":100,"completion_tokens":7,"prompt_tokens_details":{"cached_tokens":60}}}""".formatted(finish, message), 0);
    }

    @Test
    void claudeGetsTheCachedPromptTheSchemaAndTheEffort() {
        answer = c -> claudeReply("end_turn", "[{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"s\"},{\"type\":\"text\",\"text\":\"{}\"}]");

        AiRawAnswer result = claude.generate(claudeConnection(), PROMPT);

        assertThat(result).isEqualTo(new AiRawAnswer(Stop.DONE, "{}", new Usage(10, 20, 30, 40)));
        Call call = calls.get(0);
        assertThat(call.path()).isEqualTo("/v1/messages");
        assertThat(call.authorization()).isEqualTo("Bearer sk-test-claude");
        JsonNode body = call.body();
        assertThat(body.path("system").path(0).path("text").asText()).isEqualTo("STABLE");
        assertThat(body.path("system").path(0).path("cache_control").path("type").asText()).isEqualTo("ephemeral");
        assertThat(body.path("system").path(1).path("text").asText()).isEqualTo("DYNAMIC");
        assertThat(body.path("system").path(1).has("cache_control")).isFalse();
        assertThat(body.path("output_config").path("effort").asText()).isEqualTo("low");
        JsonNode schema = body.path("output_config").path("format").path("schema");
        assertThat(schema.path("additionalProperties").isBoolean()).isTrue();
        assertThat(schema.path("properties").path("action").path("enum")).hasSize(3);
        assertThat(body.path("messages")).hasSize(3);
        assertThat(body.path("messages").path(1).path("role").asText()).isEqualTo("assistant");
        assertThat(body.has("temperature")).isFalse();
    }

    @Test
    void claudeRefusalsAndCutOffsAreNotAnswers() {
        answer = c -> claudeReply("refusal", "[]");
        assertThat(claude.generate(claudeConnection(), PROMPT).stop()).isEqualTo(Stop.REFUSED);
        answer = c -> claudeReply("max_tokens", "[{\"type\":\"text\",\"text\":\"{\"}]");
        assertThat(claude.generate(claudeConnection(), PROMPT).stop()).isEqualTo(Stop.INCOMPLETE);
        answer = c -> claudeReply("schema_enforcement_failed", "[{\"type\":\"text\",\"text\":\"{}\"}]");
        assertThat(claude.generate(claudeConnection(), PROMPT).stop()).isEqualTo(Stop.INCOMPLETE);
    }

    @Test
    void providerErrorsBecomeOurCodesWithoutTheirText() {
        for (var expected : List.of(new Object[]{401, Code.INVALID_KEY}, new Object[]{404, Code.MODEL_NOT_FOUND},
                new Object[]{400, Code.BAD_REQUEST}, new Object[]{429, Code.RATE_LIMITED})) {
            answer = c -> new Reply((int) expected[0], "{\"type\":\"error\",\"error\":{\"type\":\"x\",\"message\":\"secret detail\"}}", 0);
            AiCallException a = catchThrowableOfType(() -> claude.generate(claudeConnection(), PROMPT), AiCallException.class);
            AiCallException o = catchThrowableOfType(() -> openAi.generate(compatible(), PROMPT), AiCallException.class);
            assertThat(a.code()).isEqualTo(expected[1]);
            assertThat(o.code()).isEqualTo(expected[1]);
            assertThat(a.getMessage() + o.getMessage()).doesNotContain("secret detail").doesNotContain("sk-test");
        }
    }

    @Test
    void openAisErrorCodeTellsARegionFromAKeyAndAnEmptyAccountFromALimit() {
        for (var expected : List.of(new Object[]{401, "incorrect_hostname", Code.WRONG_REGION}, new Object[]{401, "invalid_api_key", Code.INVALID_KEY},
                new Object[]{429, "credit_balance_exhausted", Code.NO_CREDIT}, new Object[]{429, "insufficient_quota", Code.NO_CREDIT},
                new Object[]{429, "rate_limit_exceeded", Code.RATE_LIMITED}, new Object[]{402, "Secret detail", Code.NO_CREDIT})) {
            answer = c -> new Reply((int) expected[0], "{\"error\":{\"code\":\"%s\",\"message\":\"secret detail\"}}".formatted(expected[1]), 0);
            AiCallException e = catchThrowableOfType(() -> openAi.generate(compatible(), PROMPT), AiCallException.class);
            assertThat(e.code()).isEqualTo(expected[2]);
            assertThat(e.getMessage()).doesNotContainIgnoringCase("secret detail");
        }
        answer = c -> new Reply(401, "<html>", 0);
        assertThat(catchThrowableOfType(() -> openAi.generate(compatible(), PROMPT), AiCallException.class).code()).isEqualTo(Code.INVALID_KEY);
    }

    @Test
    void geminiGetsAnOpenAiRequestAndItsErrorsAreRead() {
        AiConnection gemini = new AiConnection(AiProviderKind.GEMINI, base + "/v1beta/openai", "gemini-3.5-flash-lite", "low", "test-gemini");
        answer = c -> new Reply(200, """
                {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{}"}}],
                 "usage":{"prompt_tokens":100,"completion_tokens":7,"total_tokens":150}}""", 0);
        assertThat(openAi.generate(gemini, PROMPT)).isEqualTo(new AiRawAnswer(Stop.DONE, "{}", new Usage(100, 50, 0, 0)));
        Call call = calls.get(0);
        assertThat(call.path()).isEqualTo("/v1beta/openai/chat/completions");
        assertThat(call.authorization()).isEqualTo("Bearer test-gemini");
        assertThat(call.body().path("reasoning_effort").asText()).isEqualTo("low");
        assertThat(call.body().path("response_format").path("type").asText()).isEqualTo("json_schema");
        assertThat(call.body().has("store")).isFalse();

        for (var expected : List.of(new Object[]{400, "INVALID_ARGUMENT", "Please pass a valid API key", Code.INVALID_KEY, 1},
                new Object[]{400, "INVALID_ARGUMENT", "Unknown field", Code.BAD_REQUEST, 2}, new Object[]{403, "PERMISSION_DENIED", "x", Code.INVALID_KEY, 1},
                new Object[]{404, "NOT_FOUND", "x", Code.MODEL_NOT_FOUND, 1}, new Object[]{429, "RESOURCE_EXHAUSTED", "x", Code.RATE_LIMITED, 1})) {
            calls.clear();
            answer = c -> new Reply((int) expected[0], "[{\"error\":{\"code\":%s,\"message\":\"%s\",\"status\":\"%s\"}}]"
                    .formatted(expected[0], expected[2], expected[1]), 0);
            assertThat(catchThrowableOfType(() -> openAi.generate(gemini, PROMPT), AiCallException.class).code()).isEqualTo(expected[3]);
            assertThat(calls).hasSize((int) expected[4]);
        }
    }

    @Test
    void aSlowProviderIsATimeout() {
        answer = c -> new Reply(200, "{}", 1600);
        assertThat(catchThrowableOfType(() -> claude.generate(claudeConnection(), PROMPT), AiCallException.class).code()).isEqualTo(Code.TIMEOUT);
        assertThat(catchThrowableOfType(() -> openAi.generate(compatible(), PROMPT), AiCallException.class).code()).isEqualTo(Code.TIMEOUT);
    }

    @Test
    void aCompatibleApiGetsTheSchemaAndIsAskedAgainWithoutItWhenItRefuses() {
        answer = c -> c.body().has("response_format") ? new Reply(400, "{}", 0)
                : openAiReply("stop", "{\"role\":\"assistant\",\"content\":\"{}\"}");

        AiRawAnswer result = openAi.generate(compatible(), PROMPT);

        assertThat(result).isEqualTo(new AiRawAnswer(Stop.DONE, "{}", new Usage(40, 7, 0, 60)));
        assertThat(calls).hasSize(2);
        Call first = calls.get(0);
        assertThat(first.path()).isEqualTo("/v1/chat/completions");
        assertThat(first.authorization()).isEqualTo("Bearer sk-test-other");
        assertThat(first.body().path("response_format").path("json_schema").path("strict").asBoolean()).isTrue();
        assertThat(first.body().path("messages")).hasSize(4);
        assertThat(first.body().path("messages").path(0).path("content").asText()).isEqualTo("STABLE\n\nDYNAMIC");
        assertThat(calls.get(1).body().has("reasoning_effort")).isFalse();
    }

    @Test
    void openAiRefusalsAndCutOffsAreNotAnswers() {
        answer = c -> openAiReply("content_filter", "{\"content\":null}");
        assertThat(openAi.generate(compatible(), PROMPT).stop()).isEqualTo(Stop.REFUSED);
        answer = c -> openAiReply("stop", "{\"content\":null,\"refusal\":\"no\"}");
        assertThat(openAi.generate(compatible(), PROMPT).stop()).isEqualTo(Stop.REFUSED);
        answer = c -> openAiReply("length", "{\"content\":\"{\"}");
        assertThat(openAi.generate(compatible(), PROMPT).stop()).isEqualTo(Stop.INCOMPLETE);
    }

    @Test
    void theBedrockClientIsBuiltForIndia() {
        // No call is made: the backend is Mumbai's and the key goes as a bearer token
        var backend = com.anthropic.bedrock.backends.BedrockBackend.builder().apiKey("k")
                .region(software.amazon.awssdk.regions.Region.AP_SOUTH_1).build();
        assertThat(backend.baseUrl()).contains("ap-south-1");
    }
}
