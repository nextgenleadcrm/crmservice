package com.kvs.crm.channel.job;

import com.kvs.core.messaging.JobContext;
import com.kvs.core.messaging.JobHandler;
import com.kvs.crm.channel.service.InboundMedia;
import com.kvs.crm.channel.service.MetaCallException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Runs channel.inbound-media: fetches one file a customer sent (docs/plans/31-inbound-media.md). After the last attempt the file
 * is marked FAILED and the job ends normally: the hourly sweep tries again, so one photo does not raise a dead-job alert.
 */
@Slf4j
@Component
public class InboundMediaJob implements JobHandler {

    public static final String TYPE = "channel.inbound-media";
    public static final int MAX_ATTEMPTS = 3;

    public record Payload(String messageId) {
    }

    private final InboundMedia media;

    public InboundMediaJob(InboundMedia media) {
        this.media = media;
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
        UUID messageId = UUID.fromString(job.payload(Payload.class).messageId());
        try {
            media.fetch(messageId);
        } catch (MetaCallException e) {
            if (job.attempt() < MAX_ATTEMPTS) {
                throw e;
            }
            log.warn("The file of message {} was not fetched (step {}, code {}): {}", messageId, e.error().step(), e.error().code(), e.getMessage());
            media.failed(messageId, e.getMessage());
        }
    }
}
