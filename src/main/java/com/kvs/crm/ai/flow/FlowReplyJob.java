package com.kvs.crm.ai.flow;

import com.kvs.core.messaging.JobContext;
import com.kvs.core.messaging.JobHandler;
import com.kvs.core.messaging.JobQueue;
import com.kvs.crm.ai.autoreply.AgentLine;
import com.kvs.crm.automation.service.AgentAsked;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Runs ai.flow-reply: one customer message at a flow's ai_reply step, for the agent to answer */
@Component
public class FlowReplyJob implements JobHandler {

    public static final String TYPE = "ai.flow-reply";
    /** Once: after a crash we can't know whether the customer got the answer. The flow's timeout then gives the lead to a person. */
    static final int MAX_ATTEMPTS = 1;

    /** waits: how often it went back to the queue */
    public record Payload(AgentAsked asked, int waits) {
    }

    private final FlowReplyService service;
    private final AgentLine line;
    private final JobQueue jobs;

    public FlowReplyJob(FlowReplyService service, AgentLine line, JobQueue jobs) {
        this.service = service;
        this.line = line;
        this.jobs = jobs;
    }

    /** In the message's own transaction, so the job is there exactly when the message is kept */
    @EventListener
    public void onAgentAsked(AgentAsked asked) {
        jobs.enqueue(TYPE, new Payload(asked, 0), asked.runId() + ":" + asked.messageId(), MAX_ATTEMPTS);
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
        line.run(TYPE, MAX_ATTEMPTS, payload.waits(), new Payload(payload.asked(), payload.waits() + 1),
                () -> service.answer(payload.asked()), () -> service.giveUp(payload.asked()));
    }
}
