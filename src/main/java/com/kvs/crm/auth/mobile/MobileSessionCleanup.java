package com.kvs.crm.auth.mobile;

import com.kvs.core.scheduling.JobLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Deletes the mobile app's old sessions once a day: each sign-in adds a row to common.mobile_session, and an ended one is of no use
 * after a while. The table is shared, so this runs once and not for each tenant. Disable with crm.mobile.scheduler-enabled=false
 * (tests do this and call deleteOld).
 */
@Component
public class MobileSessionCleanup {

    static final Duration KEEP = Duration.ofDays(30);

    private static final Logger log = LoggerFactory.getLogger(MobileSessionCleanup.class);

    private final ObjectProvider<JobLock> jobLock;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final boolean enabled;

    public MobileSessionCleanup(ObjectProvider<JobLock> jobLock, JdbcTemplate jdbc, Clock clock,
                                @Value("${crm.mobile.scheduler-enabled:true}") boolean enabled) {
        this.jobLock = jobLock;
        this.jdbc = jdbc;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(cron = "0 0 4 * * *", zone = "Asia/Kolkata")
    public void run() {
        if (!enabled) {
            return;
        }
        JobLock.runOnce(jobLock.getIfAvailable(), "auth.mobile-session-cleanup", Duration.ofMinutes(30), Duration.ofSeconds(20), () -> {
            int deleted = deleteOld(clock.instant());
            log.info("Mobile session cleanup: {} old session(s) deleted", deleted);
        });
    }

    /** Deletes the sessions, of every tenant, that ended or expired more than KEEP ago. Returns how many. */
    public int deleteOld(Instant now) {
        Timestamp before = Timestamp.from(now.minus(KEEP));
        return jdbc.update("DELETE FROM common.mobile_session WHERE revoked_at < ? OR expires_at < ?", before, before);
    }
}
