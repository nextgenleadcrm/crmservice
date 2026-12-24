package com.kvs.crm.ai.autoreply;

import com.kvs.core.messaging.JobQueue;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.ai.config.AiRateLimiter;
import com.kvs.crm.ai.provider.AiProperties;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.Semaphore;

/**
 * The line for the jobs that call the model for a customer. A call can take 30 seconds and shares its worker threads with every
 * inbound message, so only a few run at once; the others go back to the queue for a few seconds. So does a message that comes
 * when the tenant's calls for this minute are used up: it may be an emergency, so it is never dropped for that.
 */
@Component
public class AgentLine {

    private static final int WAIT_SECONDS = 3;
    /** After two minutes in line the answer would come too late */
    static final int MAX_WAITS = 40;

    /** This minute's calls are used up. Thrown by takeCall, before anything was done for the message. */
    static class Busy extends RuntimeException {
        Busy() {
            super("The model calls of this minute are used up", null, false, false);
        }
    }

    private final JobQueue jobs;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Semaphore slots;
    private final AiRateLimiter limiter;
    private final int callsPerMinute;

    public AgentLine(JobQueue jobs, JdbcTemplate jdbc, TransactionTemplate tx, AiRateLimiter limiter, AiProperties props) {
        this.jobs = jobs;
        this.jdbc = jdbc;
        this.tx = tx;
        this.slots = new Semaphore(props.autoReplyAtOnce());
        this.limiter = limiter;
        this.callsPerMinute = props.autoReplyPerMinute();
    }

    /** Counts one model call for the tenant. Ask it right before the call, inside run's work: when the minute is full, run queues the job again. */
    public void takeCall() {
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        try {
            limiter.check("auto-reply:" + tenant, callsPerMinute);
        } catch (ApiException e) {
            throw new Busy();
        }
    }

    /**
     * Does the work now, or queues the job again when every place, or every call of this minute, is taken.
     *
     * @param waits       how often this job has gone back already
     * @param nextPayload the same job with one wait more
     * @param tooLong     runs instead of the work when the job has waited too long
     */
    public void run(String type, int maxAttempts, int waits, Object nextPayload, Runnable work, Runnable tooLong) {
        if (!slots.tryAcquire()) {
            waitOrStop(type, maxAttempts, waits, nextPayload, tooLong);
            return;
        }
        try {
            work.run();
        } catch (Busy e) {
            waitOrStop(type, maxAttempts, waits, nextPayload, tooLong);
        } finally {
            slots.release();
        }
    }

    private void waitOrStop(String type, int maxAttempts, int waits, Object nextPayload, Runnable tooLong) {
        if (waits >= MAX_WAITS) {
            tooLong.run();
            return;
        }
        tx.executeWithoutResult(status -> {
            UUID next = jobs.enqueue(type, nextPayload, null, maxAttempts);
            jdbc.update("UPDATE job SET run_after = now() + make_interval(secs => ?) WHERE job_id = ?", WAIT_SECONDS, next);
        });
    }
}
