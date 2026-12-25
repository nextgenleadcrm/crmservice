package com.kvs.crm.notification.push;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.io.IOException;
import java.net.HttpRetryException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * Expo's push service: send, and read the receipts. Only a few calls run at once, each with a short timeout, since the job worker's
 * threads are the ones that answer customers. Every failure has a fixed text: Expo's own errors quote push tokens.
 */
@Component
class ExpoPush {

    /** Expo's limit for one request. The receipts' own limit is 1000. */
    static final int MAX_MESSAGES = 100;
    static final String DEVICE_NOT_REGISTERED = "DeviceNotRegistered";

    /** The call failed. With retry it may work later (no answer, too many requests, or an error at Expo). */
    static class ExpoException extends RuntimeException {
        final boolean retry;
        /** Expo read the request and refused all of it (400) */
        final boolean refused;

        ExpoException(String message, boolean retry) {
            this(message, retry, false);
        }

        ExpoException(String message, boolean retry, boolean refused) {
            super(message);
            this.retry = retry;
            this.refused = refused;
        }
    }

    /** Every place is taken: ask again in a moment. Nothing was sent. */
    static class Busy extends RuntimeException {
        Busy() {
            super("Other push alerts are being sent", null, false, false);
        }
    }

    /** One message's result: the id to read its receipt with, or Expo's error code */
    record Ticket(String id, String error) {
    }

    private final RestClient rest;
    private final Semaphore places;

    ExpoPush(PushProperties props) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(props.timeoutSeconds()));
        this.rest = RestClient.builder().baseUrl(props.baseUrl()).requestFactory(factory)
                .defaultHeader("Authorization", "Bearer " + props.accessToken()).build();
        this.places = new Semaphore(props.atOnce());
    }

    /**
     * Sends up to MAX_MESSAGES messages. The tickets are in the messages' order. Expo refuses a whole request for one message it
     * can't take (a push token of another Expo project, for example), so a refused one is sent again message by message: one phone
     * must not cost the others their alert. All of it is one place, so it can't stop halfway for want of another.
     */
    List<Ticket> send(List<Map<String, Object>> messages) {
        return inPlace(() -> {
            try {
                return sendTogether(messages);
            } catch (ExpoException e) {
                if (!e.refused || messages.size() < 2) {
                    throw e;
                }
            }
            List<Ticket> tickets = new ArrayList<>();
            for (Map<String, Object> message : messages) {
                try {
                    tickets.addAll(sendTogether(List.of(message)));
                } catch (ExpoException e) {
                    if (!e.refused) {
                        throw e; // Expo is not answering: the job tries again, or ends
                    }
                    tickets.add(new Ticket(null, "refused"));
                }
            }
            return tickets;
        });
    }

    private List<Ticket> sendTogether(List<Map<String, Object>> messages) {
        JsonNode data = post("/send", messages);
        List<Ticket> tickets = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            JsonNode ticket = data.path(i);
            tickets.add("ok".equals(ticket.path("status").asText()) ? new Ticket(ticket.path("id").asText(null), null) : new Ticket(null, error(ticket)));
        }
        return tickets;
    }

    /** What became of the tickets of one send: Expo's error code for each one that failed. Delivered and unknown ones are left out. */
    Map<String, String> failedReceipts(List<String> ticketIds) {
        JsonNode data = inPlace(() -> post("/getReceipts", Map.of("ids", ticketIds)));
        Map<String, String> failed = new LinkedHashMap<>();
        for (String id : ticketIds) {
            if ("error".equals(data.path(id).path("status").asText())) {
                failed.put(id, error(data.path(id)));
            }
        }
        return failed;
    }

    /** Runs the calls in one of the few places, or throws Busy when none is free */
    private <T> T inPlace(Supplier<T> calls) {
        if (!places.tryAcquire()) {
            throw new Busy();
        }
        try {
            return calls.get();
        } finally {
            places.release();
        }
    }

    private JsonNode post(String path, Object body) {
        try {
            JsonNode answer = rest.post().uri(path).contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                    .body(body).retrieve().body(JsonNode.class);
            if (answer == null || !answer.has("data")) {
                throw new ExpoException("Expo's answer has no data", false);
            }
            return answer.path("data");
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            throw new ExpoException("Expo answered " + status, status == 429 || status >= 500, status == 400);
        } catch (RestClientException e) {
            // The JDK's client gives a 401 to a POST as an I/O error. A timeout comes here as one too, also inside a RestClientException.
            if (e.getCause() instanceof HttpRetryException refused) {
                throw new ExpoException("Expo answered " + refused.responseCode(), false);
            }
            boolean noAnswer = e.getCause() instanceof IOException;
            throw new ExpoException(noAnswer ? "Expo did not answer" : "Expo's answer could not be read", noAnswer);
        }
    }

    private static String error(JsonNode result) {
        return result.path("details").path("error").asText("unknown");
    }
}
