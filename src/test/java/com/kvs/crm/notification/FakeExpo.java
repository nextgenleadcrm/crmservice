package com.kvs.crm.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A fake Expo push service for tests. Every message gets a ticket ("ticket-1", "ticket-2" ...), unless its token was refused with
 * {@link #refuse} or the next answers were replaced with {@link #answer}. Every call is recorded.
 */
public final class FakeExpo {

    /** One call as Expo received it */
    public record Call(String path, String authorization, JsonNode body) {
    }

    private record Reply(int status, String body) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<Call> CALLS = new CopyOnWriteArrayList<>();
    private static final Map<String, String> REFUSED = new ConcurrentHashMap<>();
    private static final Map<String, String> FAILED_RECEIPTS = new ConcurrentHashMap<>();
    private static volatile String poison;
    private static final AtomicInteger TICKETS = new AtomicInteger();
    private static volatile Reply reply;
    private static volatile long delayMs;
    private static final HttpServer SERVER = start();

    private FakeExpo() {
    }

    public static String url() {
        return "http://127.0.0.1:" + SERVER.getAddress().getPort() + "/push";
    }

    public static void reset() {
        CALLS.clear();
        REFUSED.clear();
        FAILED_RECEIPTS.clear();
        TICKETS.set(0);
        reply = null;
        poison = null;
        delayMs = 0;
    }

    /** Any request with a message to this token is refused as a whole (400), as Expo does with tokens of different projects */
    public static void refuseRequestsWith(String pushToken) {
        poison = pushToken;
    }

    /** Every message to this token gets an error ticket */
    public static void refuse(String pushToken, String error) {
        REFUSED.put(pushToken, error);
    }

    public static void failReceipt(String ticket, String error) {
        FAILED_RECEIPTS.put(ticket, error);
    }

    /** Every call gets this answer until the next reset */
    public static void answer(int status, String body) {
        reply = new Reply(status, body);
    }

    public static void answerNormally() {
        reply = null;
        delayMs = 0;
    }

    public static void delay(long ms) {
        delayMs = ms;
    }

    public static List<Call> calls() {
        return List.copyOf(CALLS);
    }

    /** Every message sent so far, in order */
    public static List<JsonNode> messages() {
        List<JsonNode> all = new java.util.ArrayList<>();
        CALLS.stream().filter(c -> c.path().endsWith("/send")).forEach(c -> c.body().forEach(all::add));
        return all;
    }

    private static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", FakeExpo::handle);
            server.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "fake-expo");
                t.setDaemon(true);
                return t;
            }));
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot start the fake Expo server", e);
        }
    }

    private static void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        JsonNode body = JSON.readTree(exchange.getRequestBody().readAllBytes());
        CALLS.add(new Call(path, exchange.getRequestHeaders().getFirst("Authorization"), body));
        boolean poisoned = poison != null && body.toString().contains(poison);
        Reply now = reply != null ? reply : poisoned ? new Reply(400, "{\"errors\":[{\"message\":\"" + poison + " is of another project\"}]}") : new Reply(200, path.endsWith("/send") ? tickets(body) : receipts(body));
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        byte[] out = now.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        try (OutputStream os = exchange.getResponseBody()) {
            exchange.sendResponseHeaders(now.status(), out.length);
            os.write(out);
        } catch (IOException e) {
            // the caller gave up waiting
        }
        exchange.close();
    }

    private static String tickets(JsonNode messages) throws IOException {
        List<Object> data = new java.util.ArrayList<>();
        for (JsonNode message : messages) {
            String to = message.path("to").asText();
            String error = REFUSED.get(to);
            // Expo quotes the token in its text, as the real service does
            data.add(error == null ? Map.of("status", "ok", "id", "ticket-" + TICKETS.incrementAndGet())
                    : Map.of("status", "error", "message", "\"" + to + "\" is not a registered push notification recipient", "details", Map.of("error", error)));
        }
        return JSON.writeValueAsString(Map.of("data", data));
    }

    private static String receipts(JsonNode body) throws IOException {
        Map<String, Object> data = new java.util.HashMap<>();
        for (JsonNode id : body.path("ids")) {
            String error = FAILED_RECEIPTS.get(id.asText());
            data.put(id.asText(), error == null ? Map.of("status", "ok")
                    : Map.of("status", "error", "message", "The phone said no", "details", Map.of("error", error)));
        }
        return JSON.writeValueAsString(Map.of("data", data));
    }
}
