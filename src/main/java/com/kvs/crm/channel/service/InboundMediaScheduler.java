package com.kvs.crm.channel.service;

import com.kvs.core.scheduling.JobLock;
import com.kvs.core.tenancy.TenantJobs;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** Runs the sweep of customers' files a minute after the start and then hourly, for every tenant (plan 31). Tests drive InboundMedia directly. */
@Component
public class InboundMediaScheduler {

    private final ObjectProvider<JobLock> jobLock;
    private final TenantJobs tenantJobs;
    private final InboundMedia media;
    private final boolean enabled;

    public InboundMediaScheduler(ObjectProvider<JobLock> jobLock, TenantJobs tenantJobs, InboundMedia media,
                                 @Value("${crm.inbound-media.scheduler-enabled:true}") boolean enabled) {
        this.jobLock = jobLock;
        this.tenantJobs = tenantJobs;
        this.media = media;
        this.enabled = enabled;
    }

    @Scheduled(initialDelay = 60_000, fixedDelay = 3_600_000)
    public void run() {
        if (!enabled) {
            return;
        }
        JobLock.runOnce(jobLock.getIfAvailable(), "channel.inbound-media-sweep", Duration.ofMinutes(10), Duration.ofSeconds(20),
                () -> tenantJobs.forEachSchool("Inbound media sweep", tenantId -> media.sweep()));
    }
}
