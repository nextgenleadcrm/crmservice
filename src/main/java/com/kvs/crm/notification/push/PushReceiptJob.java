package com.kvs.crm.notification.push;

import com.kvs.core.messaging.JobContext;
import com.kvs.core.messaging.JobHandler;
import com.kvs.crm.auth.mobile.MobileSessions;
import com.kvs.crm.notification.push.ExpoPush.Busy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Runs notification.push-receipts, 15 minutes after a push: Google and Apple tell Expo only then that a phone is gone (the app was
 * removed, or alerts were switched off), and its push token is cleared.
 */
@Slf4j
@Component
public class PushReceiptJob implements JobHandler {

    public static final String TYPE = "notification.push-receipts";
    private static final Duration WHEN_BUSY = Duration.ofSeconds(30);

    /** Each Expo ticket id with the mobile session it was sent to, and when */
    public record Payload(Map<String, UUID> sessions, Instant sentAt) {
    }

    private final ExpoPush expo;
    private final PushProperties props;
    private final PushQueue queue;
    private final MobileSessions sessions;

    PushReceiptJob(ExpoPush expo, PushProperties props, PushQueue queue, MobileSessions sessions) {
        this.expo = expo;
        this.props = props;
        this.queue = queue;
        this.sessions = sessions;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public int maxAttempts() {
        return PushQueue.MAX_ATTEMPTS;
    }

    @Override
    public void run(JobContext job) {
        try {
            if (props.on()) {
                read(job);
            }
        } catch (RuntimeException e) {
            if (PushQueue.tryAgain(e, job.attempt())) {
                throw e;
            }
            log.warn("Push receipts of job {} were given up: {}", job.jobId(), PushQueue.reason(e));
        }
    }

    private void read(JobContext job) {
        Payload payload = job.payload(Payload.class);
        // One push goes to at most MAX_MESSAGES phones, so its tickets fit in one request
        Map<String, String> failed;
        try {
            failed = expo.failedReceipts(List.copyOf(payload.sessions().keySet()));
        } catch (Busy e) {
            queue.putBack(job.jobId(), WHEN_BUSY);
            return;
        }
        failed.forEach((ticket, error) -> {
            UUID session = payload.sessions().get(ticket);
            if (ExpoPush.DEVICE_NOT_REGISTERED.equals(error)) {
                sessions.forgetPhone(session, payload.sentAt());
            } else {
                log.warn("A push for session {} was not delivered: {}", session, error);
            }
        });
    }
}
