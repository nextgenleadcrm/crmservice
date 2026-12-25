package com.kvs.crm.notification.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Keeps each signed-in browser's event stream and sends it the events meant for it. Events are published after the
 * transaction that caused them commits, so nobody hears about a change that was rolled back. Each stream sees only
 * its own tenant.
 */
@Component
public class LiveHub {

    static final Duration STREAM_TIMEOUT = Duration.ofMinutes(30);

    /** web: a browser reads the stream, not the mobile app */
    public record Subscription(String tenant, UUID userId, boolean manager, boolean web, SseEmitter emitter) {
    }

    private final CopyOnWriteArrayList<Subscription> subscriptions = new CopyOnWriteArrayList<>();
    private final ObjectMapper json;

    public LiveHub(ObjectMapper json) {
        this.json = json;
    }

    public SseEmitter subscribe(String tenant, UUID userId, boolean manager) {
        return subscribe(tenant, userId, manager, true);
    }

    public SseEmitter subscribe(String tenant, UUID userId, boolean manager, boolean web) {
        SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT.toMillis());
        Subscription sub = new Subscription(tenant, userId, manager, web, emitter);
        subscriptions.add(sub);
        Runnable drop = () -> subscriptions.remove(sub);
        emitter.onCompletion(drop);
        emitter.onTimeout(drop);
        emitter.onError(e -> drop.run());
        send(sub, "ready", Map.of("connected", true));
        return emitter;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onEvent(LiveEvent event) {
        publish(event);
    }

    public void publish(LiveEvent event) {
        for (Subscription sub : matching(event)) {
            send(sub, event.type(), event.data());
        }
    }

    /** The streams that should get this event: same tenant, and either the target rep or a manager when managers is set */
    public List<Subscription> matching(LiveEvent event) {
        return subscriptions.stream()
                .filter(s -> s.tenant().equals(event.tenant()))
                .filter(s -> (event.userId() != null && event.userId().equals(s.userId())) || (event.managers() && s.manager()))
                .toList();
    }

    /** Whether the user has the web app open. Only there does a WhatsApp call ring. */
    public boolean hasWebStream(String tenant, UUID userId) {
        return subscriptions.stream().anyMatch(s -> s.web() && s.tenant().equals(tenant) && s.userId().equals(userId));
    }

    public int subscriberCount() {
        return subscriptions.size();
    }

    /** Comments every 25 seconds keep proxies from closing idle streams, and remove streams that have gone away */
    @Scheduled(fixedDelay = 25_000)
    public void heartbeat() {
        for (Subscription sub : subscriptions) {
            try {
                sub.emitter().send(SseEmitter.event().comment("ping"));
            } catch (IOException | IllegalStateException e) {
                subscriptions.remove(sub);
            }
        }
    }

    private void send(Subscription sub, String type, Object data) {
        try {
            sub.emitter().send(SseEmitter.event().name(type).data(writeJson(data)));
        } catch (IOException | IllegalStateException e) {
            subscriptions.remove(sub);
        }
    }

    private String writeJson(Object data) {
        try {
            return json.writeValueAsString(data);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not write a live event", e);
        }
    }
}
