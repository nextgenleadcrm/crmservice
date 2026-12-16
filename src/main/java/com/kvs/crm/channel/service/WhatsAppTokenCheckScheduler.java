package com.kvs.crm.channel.service;

import com.kvs.core.scheduling.JobLock;
import com.kvs.core.tenancy.TenantJobs;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** Runs the Embedded Signup token check once a day, for every tenant (plan 23, §7). Tests drive WhatsAppTokenCheck directly. */
@Component
public class WhatsAppTokenCheckScheduler {

    private final ObjectProvider<JobLock> jobLock;
    private final TenantJobs tenantJobs;
    private final WhatsAppTokenCheck check;

    public WhatsAppTokenCheckScheduler(ObjectProvider<JobLock> jobLock, TenantJobs tenantJobs, WhatsAppTokenCheck check) {
        this.jobLock = jobLock;
        this.tenantJobs = tenantJobs;
        this.check = check;
    }

    @Scheduled(cron = "0 30 3 * * *", zone = "Asia/Kolkata")
    public void run() {
        JobLock.runOnce(jobLock.getIfAvailable(), "channel.whatsapp-token-check", Duration.ofMinutes(30), Duration.ofSeconds(20),
                () -> tenantJobs.forEachSchool("WhatsApp token check", tenantId -> check.checkTenant()));
    }
}
