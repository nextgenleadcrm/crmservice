package com.kvs.crm.channel;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A fake Meta Graph server for tests. It answers by method and path. A call with no reply gets a 500 that names the path,
 * so a missing reply shows up as a failed test. Every call is recorded.
 */
final class FakeMeta {

    /** One call as Meta received it: the query and the Authorization header are kept so a test can check which token was sent. */
    record Call(String method, String path, String query, String authorization, String body) {
    }

    private record Reply(int status, byte[] body) {
    }

    private static final Map<String, Reply> REPLIES = new ConcurrentHashMap<>();
    private static final List<Call> CALLS = new CopyOnWriteArrayList<>();
    private static final HttpServer SERVER = start();

    private FakeMeta() {
    }

    static int port() {
        return SERVER.getAddress().getPort();
    }

    static void reply(String method, String path, int status, String body) {
        REPLIES.put(method + " " + path, new Reply(status, body.getBytes(StandardCharsets.UTF_8)));
    }

    /** The answer for a call whose decoded query holds the text; it goes before the path's plain reply */
    static void replyWhenAsked(String method, String path, String queryPart, int status, String body) {
        REPLIES.put(method + " " + path + " ? " + queryPart, new Reply(status, body.getBytes(StandardCharsets.UTF_8)));
    }

    /** A file, as Meta's download link returns it */
    static void replyBytes(String method, String path, int status, byte[] body) {
        REPLIES.put(method + " " + path, new Reply(status, body));
    }

    static void reset() {
        REPLIES.clear();
        CALLS.clear();
    }

    static List<Call> calls() {
        return List.copyOf(CALLS);
    }

    private static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", FakeMeta::handle);
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot start the fake Meta server", e);
        }
    }

    private static void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String query = exchange.getRequestURI().getRawQuery();
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        CALLS.add(new Call(exchange.getRequestMethod(), path, query == null ? "" : query, authorization == null ? "" : authorization, body));
        String asked = exchange.getRequestMethod() + " " + path + " ? ";
        String decoded = exchange.getRequestURI().getQuery();
        Reply special = REPLIES.entrySet().stream()
                .filter(r -> decoded != null && r.getKey().startsWith(asked) && decoded.contains(r.getKey().substring(asked.length())))
                .map(Map.Entry::getValue).findFirst().orElse(null);
        Reply reply = special != null ? special : REPLIES.getOrDefault(exchange.getRequestMethod() + " " + path,
                new Reply(500, ("{\"error\":{\"message\":\"No fake reply for " + path + "\",\"code\":1}}").getBytes(StandardCharsets.UTF_8)));
        byte[] out = reply.body();
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(reply.status(), out.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(out);
        }
        exchange.close();
    }
}
