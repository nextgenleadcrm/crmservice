package com.kvs.crm.notification.push;

import com.kvs.core.messaging.JobFailedException;
import com.kvs.core.messaging.JobQueue;
import com.kvs.crm.notification.push.ExpoPush.ExpoException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.UUID;

/** What the two push jobs share: queueing a job for later, and when a failure is worth another try */
@Component
class PushQueue {

    /** The tries come after 30 seconds and 2 more minutes, which is within a new lead's 5 */
    static final int MAX_ATTEMPTS = 3;

    private final JobQueue jobs;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    PushQueue(JobQueue jobs, JdbcTemplate jdbc, TransactionTemplate tx) {
        this.jobs = jobs;
        this.jdbc = jdbc;
        this.tx = tx;
    }

    void later(String type, Object payload, Duration wait) {
        tx.executeWithoutResult(status -> {
            UUID job = jobs.enqueue(type, payload, null, MAX_ATTEMPTS);
            jdbc.update("UPDATE job SET run_after = now() + make_interval(secs => ?) WHERE job_id = ?", wait.toSeconds(), job);
        });
    }

    /**
     * Puts the job that is running back in the queue, as if it had not run: the same row, and the try is not counted. The handler
     * must then end normally. JobWorker closes a job with "WHERE job_id = ? AND locked_by = ?", which this row no longer matches.
     */
    void putBack(UUID job, Duration wait) {
        jdbc.update("UPDATE job SET status = 'QUEUED', attempts = greatest(attempts - 1, 0), run_after = now() + make_interval(secs => ?), "
                + "locked_by = NULL, locked_until = NULL, updated_at = now() WHERE job_id = ? AND status = 'RUNNING'", wait.toMillis() / 1000.0, job);
    }

    /** False when the job must end here. It then ends normally: a push that was not delivered is no reason for a dead-job alert. */
    static boolean tryAgain(RuntimeException e, int attempt) {
        boolean canHelp = !(e instanceof JobFailedException) && !(e instanceof ExpoException expo && !expo.retry);
        return canHelp && attempt < MAX_ATTEMPTS;
    }

    /** For the log: our own fixed text, or only the kind of any other failure */
    static String reason(RuntimeException e) {
        return e instanceof ExpoException ? e.getMessage() : e.getClass().getSimpleName();
    }
}
