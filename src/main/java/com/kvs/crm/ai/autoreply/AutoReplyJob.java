package com.kvs.crm.ai.autoreply;

import com.kvs.core.messaging.JobContext;
import com.kvs.core.messaging.JobHandler;
import com.kvs.core.messaging.JobQueue;
import com.kvs.crm.ai.config.AiConfigService;
import com.kvs.crm.ai.provider.AiProperties;
import com.kvs.crm.channel.service.CustomerWrote;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.Semaphore;

/**
 * Runs ai.auto-reply: one customer message for the agent to answer. The webhook's job never calls the model itself. A model
 * call can take 30 seconds and shares its worker threads with every inbound message, so only a few run at once; the others go
 * back to the queue for a few seconds.
 */
@Component
public class AutoReplyJob implements JobHandler {

    public static final String TYPE = "ai.auto-reply";
    static final int MAX_ATTEMPTS = 2;
    private static final int WAIT_SECONDS = 3;
    /** After two minutes in line the answer would come too late */
    private static final int MAX_WAITS = 40;

    /** waits: how often it went back to the queue */
    public record Payload(String messageId, int waits) {
    }

    private final AutoReplyService service;
    private final AiConfigService config;
    private final JobQueue jobs;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Semaphore slots;

    public AutoReplyJob(AutoReplyService service, AiConfigService config, JobQueue jobs, JdbcTemplate jdbc, TransactionTemplate tx, AiProperties props) {
        this.service = service;
        this.config = config;
        this.jobs = jobs;
        this.jdbc = jdbc;
        this.tx = tx;
        this.slots = new Semaphore(props.autoReplyAtOnce());
    }

    /** In the message's own transaction. The key is Meta's id: a message delivered twice gets one job. */
    @EventListener
    public void onCustomerWrote(CustomerWrote event) {
        if (config.autoReplyOn()) {
            jobs.enqueue(TYPE, new Payload(event.messageId().toString(), 0), event.metaMessageId(), MAX_ATTEMPTS);
        }
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public int maxAttempts() {
        return MAX_ATTEMPTS;
    }

    @Override
    public void run(JobContext job) {
        Payload payload = job.payload(Payload.class);
        if (!slots.tryAcquire()) {
            waitInLine(payload);
            return;
        }
        try {
            service.answer(UUID.fromString(payload.messageId()));
        } finally {
            slots.release();
        }
    }

    private void waitInLine(Payload payload) {
        if (payload.waits() >= MAX_WAITS) {
            return;
        }
        tx.executeWithoutResult(status -> {
            UUID next = jobs.enqueue(TYPE, new Payload(payload.messageId(), payload.waits() + 1), null, MAX_ATTEMPTS);
            jdbc.update("UPDATE job SET run_after = now() + make_interval(secs => ?) WHERE job_id = ?", WAIT_SECONDS, next);
        });
    }
}
