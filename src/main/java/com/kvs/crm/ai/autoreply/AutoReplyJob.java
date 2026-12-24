package com.kvs.crm.ai.autoreply;

import com.kvs.core.messaging.JobContext;
import com.kvs.core.messaging.JobHandler;
import com.kvs.core.messaging.JobQueue;
import com.kvs.crm.ai.config.AiConfigService;
import com.kvs.crm.channel.service.CustomerWrote;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Runs ai.auto-reply: one customer message for the agent to answer. The webhook's job never calls the model itself. */
@Slf4j
@Component
public class AutoReplyJob implements JobHandler {

    public static final String TYPE = "ai.auto-reply";
    static final int MAX_ATTEMPTS = 2;

    /** waits: how often it went back to the queue */
    public record Payload(String messageId, int waits) {
    }

    private final AutoReplyService service;
    private final AiConfigService config;
    private final AgentLine line;
    private final JobQueue jobs;

    public AutoReplyJob(AutoReplyService service, AiConfigService config, AgentLine line, JobQueue jobs) {
        this.service = service;
        this.config = config;
        this.line = line;
        this.jobs = jobs;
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
        line.run(TYPE, MAX_ATTEMPTS, payload.waits(), new Payload(payload.messageId(), payload.waits() + 1),
                () -> service.answer(UUID.fromString(payload.messageId())),
                () -> log.warn("No automatic reply for message {}: it waited too long", payload.messageId()));
    }
}
