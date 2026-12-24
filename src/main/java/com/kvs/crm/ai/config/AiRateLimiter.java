package com.kvs.crm.ai.config;

import com.kvs.crm.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Limits how many paid model calls one user, or one tenant, can start in a minute. The key says who and for what. In memory, which is right for one replica. */
@Component
public class AiRateLimiter {

    private final Clock clock;
    private final Map<String, Deque<Instant>> recent = new ConcurrentHashMap<>();

    public AiRateLimiter(Clock clock) {
        this.clock = clock;
    }

    public void check(String key, int perMinute) {
        Instant now = clock.instant();
        Deque<Instant> times = recent.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (times) {
            Instant cutoff = now.minus(Duration.ofMinutes(1));
            while (!times.isEmpty() && times.peekFirst().isBefore(cutoff)) {
                times.pollFirst();
            }
            if (times.size() >= perMinute) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_requests", "Too many messages in a minute. Wait a minute and try again.");
            }
            times.addLast(now);
        }
    }

    public void reset() {
        recent.clear();
    }
}
