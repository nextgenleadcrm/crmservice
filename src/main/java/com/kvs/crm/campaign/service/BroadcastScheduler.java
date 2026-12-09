package com.kvs.crm.campaign.service;

import com.kvs.core.scheduling.JobLock;
import com.kvs.core.tenancy.TenantJobs;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/** Runs the broadcast tick every minute for every tenant, once across instances (JobLock). Off in tests. */
@Component
public class BroadcastScheduler {

    private final ObjectProvider<JobLock> jobLock;
    private final TenantJobs tenantJobs;
    private final BroadcastTick tick;
    private final Clock clock;
    private final boolean enabled;

    public BroadcastScheduler(ObjectProvider<JobLock> jobLock, TenantJobs tenantJobs, BroadcastTick tick, Clock clock,
                              @Value("${crm.broadcast.scheduler-enabled:true}") boolean enabled) {
        this.jobLock = jobLock;
        this.tenantJobs = tenantJobs;
        this.tick = tick;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 60_000)
    public void run() {
        if (!enabled) {
            return;
        }
        JobLock.runOnce(jobLock.getIfAvailable(), "campaign.broadcast-tick", Duration.ofMinutes(2), Duration.ofSeconds(20),
                () -> tenantJobs.forEachSchool("Broadcast tick", tenantId -> {
                    if (tick.hasWork()) {
                        tick.tick(clock.instant());
                    }
                }));
    }
}
