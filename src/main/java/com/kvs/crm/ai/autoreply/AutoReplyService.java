package com.kvs.crm.ai.autoreply;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.ai.autoreply.AutoReplyGate.Waiting;
import com.kvs.crm.ai.config.AiConfigService;
import com.kvs.crm.ai.config.AiConfigService.Ready;
import com.kvs.crm.ai.config.AiRateLimiter;
import com.kvs.crm.ai.draft.LeadPrompts;
import com.kvs.crm.ai.draft.LeadPrompts.Lead;
import com.kvs.crm.ai.prompt.AgentAnswer;
import com.kvs.crm.ai.prompt.AgentAnswer.Action;
import com.kvs.crm.ai.provider.AiProperties;
import com.kvs.crm.ai.usage.AgentRunner;
import com.kvs.crm.ai.usage.AiUsageLog.Call;
import com.kvs.crm.ai.usage.AiUsageLog.Mode;
import com.kvs.crm.channel.service.ContactMessenger;
import com.kvs.crm.inbox.service.ConversationAgent;
import com.kvs.crm.notification.service.LiveEvent;
import com.kvs.crm.web.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The agent's own reply to a customer whose lead waits for a person (plan 21, phase 4). It stops without a word at the first
 * check that fails: the lead then waits for a person, as it would without the agent. Everything is checked again after the
 * model has answered, because a rep may have taken the lead meanwhile.
 */
@Slf4j
@Service
public class AutoReplyService {

    static final String EMERGENCY = "emergency";
    static final String REPLY_LIMIT = "reply_limit";

    private final AiConfigService config;
    private final AutoReplyGate gate;
    private final DailyLimit dailyLimit;
    private final AiRateLimiter limiter;
    private final AiProperties props;
    private final LeadPrompts prompts;
    private final AgentRunner agent;
    private final ConversationAgent conversations;
    private final ContactMessenger messenger;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public AutoReplyService(AiConfigService config, AutoReplyGate gate, DailyLimit dailyLimit, AiRateLimiter limiter, AiProperties props,
                            LeadPrompts prompts, AgentRunner agent, ConversationAgent conversations, ContactMessenger messenger,
                            ApplicationEventPublisher events, TransactionTemplate tx, JdbcTemplate jdbc, Clock clock) {
        this.config = config;
        this.gate = gate;
        this.dailyLimit = dailyLimit;
        this.limiter = limiter;
        this.props = props;
        this.prompts = prompts;
        this.agent = agent;
        this.conversations = conversations;
        this.messenger = messenger;
        this.events = events;
        this.tx = tx;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Not in a transaction: the model call can take 30 seconds. Nothing is thrown once something may have been sent. */
    public void answer(UUID messageId) {
        Ready ready = config.readyToAutoReply().orElse(null);
        Waiting waiting = ready == null ? null : gate.check(messageId).orElse(null);
        if (waiting == null || waiting.overtaken() || dailyLimit.reached(ready.dailyTokenCap())) {
            return;
        }
        if (waiting.replies() >= ready.maxReplies()) {
            handOff(waiting, REPLY_LIMIT);
            return;
        }
        AgentAnswer answer = ask(ready, waiting).orElse(null);
        if (answer == null) {
            return;
        }
        switch (answer.action()) {
            case REPLY -> {
                if (conversations.claim(waiting.conversationId(), messageId, waiting.owner(), ready.maxReplies())) {
                    send(waiting, answer.reply());
                }
            }
            case HANDOFF -> handOff(waiting, answer.reason());
            case EMERGENCY -> emergency(waiting, answer.reply());
        }
    }

    /** Empty when the call failed, or its answer came too late */
    private Optional<AgentAnswer> ask(Ready ready, Waiting waiting) {
        try {
            limiter.check("auto-reply:" + tenant(), props.autoReplyPerMinute());
            Lead lead = prompts.lead(waiting.dealId());
            var prompt = prompts.prompt(ready, lead, prompts.turns(lead));
            showTyping(waiting);
            // The count starts again after a person wrote, so the customer is told again that this is not a person
            boolean firstReply = waiting.replies() == 0 || !hasReplied(waiting.conversationId());
            return agent.ask(new Call(Mode.AUTO_REPLY, null, waiting.dealId()), ready, prompt, firstReply,
                    answer -> tooLate(waiting, answer));
        } catch (ApiException e) {
            log.warn("No automatic reply for lead {}: {}", waiting.dealId(), e.code());
            return Optional.empty();
        }
    }

    /** A newer text has its own job. Only an emergency is not dropped for it: that job may not see one. */
    private boolean tooLate(Waiting before, AgentAnswer answer) {
        Waiting now = gate.check(before.messageId()).orElse(null);
        return now == null || !Objects.equals(now.owner(), before.owner()) || (now.overtaken() && answer.action() != Action.EMERGENCY);
    }

    private void handOff(Waiting waiting, String reason) {
        if (conversations.handOff(waiting.conversationId(), waiting.owner(), reason)) {
            publish(waiting);
        }
    }

    /** The people first, then the text: a failed send must not lose the alert */
    private void emergency(Waiting waiting, String text) {
        boolean ours = Boolean.TRUE.equals(tx.execute(status -> {
            if (!conversations.handOff(waiting.conversationId(), waiting.owner(), EMERGENCY)) {
                return false;
            }
            // The queue drains the oldest first. This alert replaces the one for a long wait.
            jdbc.update("UPDATE lead_routing SET queued_at = LEAST(queued_at, (SELECT min(q.queued_at) FROM lead_routing q) - interval '1 second'), "
                    + "queued_alert_sent = true WHERE deal_id = ? AND queued_at IS NOT NULL", waiting.dealId());
            String message = "Possible emergency: a customer needs a person now.";
            jdbc.update("INSERT INTO alert (tenant_id, type, deal_id, message, created_at) VALUES (?, 'AI_EMERGENCY', ?, ?, ?)",
                    tenant(), waiting.dealId(), message, Timestamp.from(clock.instant()));
            events.publishEvent(LiveEvent.toOwnerAndManagers(tenant(), waiting.owner(), "alert.created",
                    Map.of("type", "AI_EMERGENCY", "dealId", waiting.dealId(), "message", message)));
            return true;
        }));
        if (ours) {
            send(waiting, text);
        }
    }

    private void send(Waiting waiting, String text) {
        try {
            String metaId = messenger.sendText(waiting.contactId(), text);
            messenger.recordAgentMessage(waiting.conversationId(), text, metaId, clock.instant());
        } catch (RuntimeException e) {
            // Never tried again: we can't know whether the customer got it
            log.error("The automatic reply for lead {} was not sent or not saved ({})", waiting.dealId(), e.getClass().getSimpleName());
        }
        publish(waiting);
    }

    private void showTyping(Waiting waiting) {
        try {
            messenger.showTyping(waiting.conversationId(), waiting.metaMessageId());
        } catch (RuntimeException e) {
            log.info("Typing indicator not shown ({})", e.getClass().getSimpleName());
        }
    }

    /** A reply that could not be sent counts, but the customer never saw it */
    private boolean hasReplied(UUID conversationId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM messages WHERE conversation_id = ? AND ai_generated)",
                Boolean.class, conversationId));
    }

    private void publish(Waiting waiting) {
        events.publishEvent(LiveEvent.toOwnerAndManagers(tenant(), waiting.owner(), "lead.message",
                Map.of("dealId", waiting.dealId(), "conversationId", waiting.conversationId())));
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
