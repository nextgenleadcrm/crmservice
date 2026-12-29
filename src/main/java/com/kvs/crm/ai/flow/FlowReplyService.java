package com.kvs.crm.ai.flow;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.ai.autoreply.AgentLine;
import com.kvs.crm.ai.autoreply.DailyLimit;
import com.kvs.crm.ai.autoreply.EmergencyAlert;
import com.kvs.crm.ai.config.AiConfigService;
import com.kvs.crm.ai.config.AiConfigService.Ready;
import com.kvs.crm.ai.draft.LeadPrompts;
import com.kvs.crm.ai.draft.LeadPrompts.Lead;
import com.kvs.crm.ai.autoreply.AutoReplyService;
import com.kvs.crm.ai.prompt.AgentAnswer;
import com.kvs.crm.ai.prompt.AgentAnswer.Action;
import com.kvs.crm.ai.usage.AgentRunner;
import com.kvs.crm.ai.usage.AiUsageLog.Call;
import com.kvs.crm.ai.usage.AiUsageLog.Mode;
import com.kvs.crm.automation.service.AgentAsked;
import com.kvs.crm.automation.service.FlowEngine;
import com.kvs.crm.automation.service.FlowEngine.AgentTurn;
import com.kvs.crm.channel.service.ContactMessenger;
import com.kvs.crm.channel.service.SenderLock;
import com.kvs.crm.inbox.service.ConversationAgent;
import com.kvs.crm.notification.service.LiveEvent;
import com.kvs.crm.web.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The agent's answer at a flow's ai_reply step (plan 21, phase 5). The model is asked outside a transaction; what it decided is
 * applied under the customer's lock, after a look at whether the run still waits for it. Unlike an automatic reply, a failure
 * is never silent: the flow goes on by handoff_next.
 */
@Slf4j
@Service
public class FlowReplyService {

    /** The agent is off, out of tokens for today, or the provider failed */
    static final String UNAVAILABLE = "unavailable";
    /** A manager paused the agent in this conversation */
    static final String PAUSED = "paused";

    private final FlowEngine flows;
    private final AiConfigService config;
    private final DailyLimit dailyLimit;
    private final AgentLine line;
    private final LeadPrompts prompts;
    private final AgentRunner agent;
    private final ConversationAgent conversations;
    private final EmergencyAlert emergencies;
    private final ContactMessenger messenger;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public FlowReplyService(FlowEngine flows, AiConfigService config, DailyLimit dailyLimit, AgentLine line,
                            LeadPrompts prompts, AgentRunner agent, ConversationAgent conversations, EmergencyAlert emergencies,
                            ContactMessenger messenger, ApplicationEventPublisher events, TransactionTemplate tx, JdbcTemplate jdbc, Clock clock) {
        this.flows = flows;
        this.config = config;
        this.dailyLimit = dailyLimit;
        this.line = line;
        this.prompts = prompts;
        this.agent = agent;
        this.conversations = conversations;
        this.emergencies = emergencies;
        this.messenger = messenger;
        this.events = events;
        this.tx = tx;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Not in a transaction: the model call can take 30 seconds */
    public void answer(AgentAsked asked) {
        AgentTurn turn = flows.agentTurn(asked).orElse(null);
        if (turn == null || turn.overtaken()) {
            return;
        }
        if (turn.paused()) {
            handOff(asked, PAUSED);
            return;
        }
        AgentAnswer answer;
        try {
            Ready ready = config.requireLive();
            if (dailyLimit.reached(ready.dailyTokenCap())) {
                handOff(asked, UNAVAILABLE);
                return;
            }
            line.takeCall();
            Lead lead = prompts.lead(turn.dealId());
            var prompt = prompts.promptForStep(ready, lead, turn.instructions(), prompts.turns(lead));
            showTyping(turn);
            answer = agent.ask(new Call(Mode.FLOW_STEP, null, turn.dealId()), ready, prompt, !turn.told(), a -> tooLate(asked, a)).orElse(null);
        } catch (ApiException e) {
            log.warn("The flow step for lead {} goes on without the agent: {}", turn.dealId(), e.code());
            handOff(asked, UNAVAILABLE);
            return;
        }
        if (answer == null) {
            return;
        }
        switch (answer.action()) {
            case REPLY -> apply(asked, false, now -> flows.agentReplied(now, answer.reply(), answer.done(), clock.instant()));
            case HANDOFF -> apply(asked, false, now -> {
                conversations.handOff(now.conversationId(), now.owner(), answer.reason());
                flows.agentHandedOff(now, answer.reason(), clock.instant());
            });
            case EMERGENCY -> emergency(asked, answer.reply());
            // Booking is not on for a flow's step, so a booking can't come from here: a person takes it
            case BOOK -> apply(asked, false, now -> {
                conversations.handOff(now.conversationId(), now.owner(), AutoReplyService.BOOKING_REASON);
                flows.agentHandedOff(now, AutoReplyService.BOOKING_REASON, clock.instant());
            });
        }
    }

    /** The message waited too long for its turn: a person takes it */
    public void giveUp(AgentAsked asked) {
        handOff(asked, UNAVAILABLE);
    }

    /** A newer text has its own job. Only an emergency is not dropped for it: that job may not see one. */
    private boolean tooLate(AgentAsked asked, AgentAnswer answer) {
        AgentTurn now = flows.agentTurn(asked).orElse(null);
        return now == null || (now.overtaken() && answer.action() != Action.EMERGENCY);
    }

    private void handOff(AgentAsked asked, String reason) {
        apply(asked, false, now -> flows.agentHandedOff(now, reason, clock.instant()));
    }

    /**
     * The people first: the lead gets an owner (or the front of the queue) and the alert before anything is sent, so nothing
     * that fails later can lose them. The flow then goes on by handoff_next.
     */
    private void emergency(AgentAsked asked, String text) {
        boolean ours = apply(asked, true, now -> {
            conversations.handOff(now.conversationId(), now.owner(), EmergencyAlert.REASON);
            flows.routeNow(now.dealId(), clock.instant());
            UUID owner = jdbc.queryForObject("SELECT assigned_to FROM deals WHERE id = ?", UUID.class, now.dealId());
            emergencies.raise(now.dealId(), owner);
        });
        if (!ours) {
            return;
        }
        apply(asked, true, now -> {
            try {
                String metaId = messenger.sendText(now.contactId(), text);
                messenger.recordAgentMessage(now.conversationId(), text, metaId, clock.instant());
            } catch (RuntimeException e) {
                log.error("The emergency text for lead {} was not sent or not saved ({})", now.dealId(), e.getClass().getSimpleName());
            }
            flows.agentHandedOff(now, EmergencyAlert.REASON, clock.instant());
            emergencies.toFront(now.dealId()); // a route step has just queued it again, at the end
        });
    }

    /**
     * Runs the change when the run still waits for this answer. The lock is the inbound message's, so a customer who writes, or
     * taps, at the same moment is applied before or after, never in between.
     */
    private boolean apply(AgentAsked asked, boolean evenOvertaken, Consumer<AgentTurn> change) {
        AgentTurn done = tx.execute(status -> {
            UUID contact = jdbc.queryForObject("SELECT contact_id FROM flow_run WHERE id = ?", UUID.class, asked.runId());
            SenderLock.take(jdbc, contact);
            AgentTurn now = flows.agentTurn(asked).orElse(null);
            if (now == null || (now.overtaken() && !evenOvertaken)) {
                return null;
            }
            change.accept(now);
            return now;
        });
        if (done == null) {
            return false;
        }
        events.publishEvent(LiveEvent.toOwnerAndManagers(tenant(), done.owner(), "lead.message",
                Map.of("dealId", done.dealId(), "conversationId", done.conversationId())));
        return true;
    }

    private void showTyping(AgentTurn turn) {
        try {
            messenger.showTyping(turn.conversationId(), turn.metaMessageId());
        } catch (RuntimeException e) {
            log.info("Typing indicator not shown ({})", e.getClass().getSimpleName());
        }
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
