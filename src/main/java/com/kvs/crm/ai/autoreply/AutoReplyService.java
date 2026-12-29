package com.kvs.crm.ai.autoreply;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.ai.autoreply.AutoReplyGate.Waiting;
import com.kvs.crm.ai.booking.AgentBooking;
import com.kvs.crm.ai.booking.AgentBooking.Offer;
import com.kvs.crm.ai.booking.AgentBooking.Offers;
import com.kvs.crm.ai.booking.AgentBooking.Pending;
import com.kvs.crm.automation.service.FlowEngine;
import com.kvs.crm.ai.config.AiConfigService;
import com.kvs.crm.ai.config.AiConfigService.Ready;
import com.kvs.crm.ai.draft.LeadPrompts;
import com.kvs.crm.ai.draft.LeadPrompts.Lead;
import com.kvs.crm.ai.prompt.AgentAnswer;
import com.kvs.crm.ai.prompt.AgentAnswer.Action;
import com.kvs.crm.ai.prompt.AgentTexts;
import com.kvs.crm.ai.prompt.PromptBuilder;
import com.kvs.crm.ai.usage.AgentRunner;
import com.kvs.crm.ai.usage.AiUsageLog.Call;
import com.kvs.crm.ai.usage.AiUsageLog.Mode;
import com.kvs.crm.booking.service.AppointmentService;
import com.kvs.crm.channel.service.ContactMessenger;
import com.kvs.crm.inbox.service.ConversationAgent;
import com.kvs.crm.notification.service.LiveEvent;
import com.kvs.crm.web.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The agent's own reply to a customer whose lead waits for a person (plan 21, phase 4). It stops without a word at the first
 * check that fails, and a customer it gives to a person gets the handover text once: the lead then waits for a person, as it would without the agent. Everything is checked again after the
 * model has answered, because a rep may have taken the lead meanwhile.
 */
@Slf4j
@Service
public class AutoReplyService {

    static final String REPLY_LIMIT = "reply_limit";
    public static final String BOOKING_REASON = "booking";
    /** The line under a reply that offers or books a time: the server's words, so the details are exact */
    static final String APPOINTMENT_LINE = "Appointment: ";

    /** What the agent may book for this lead: the times it may offer, and the one waiting for the customer's agreement */
    private record Bookable(Offers offers, Pending pending) {
    }

    private final AiConfigService config;
    private final AgentBooking agentBooking;
    private final AppointmentService appointments;
    private final AutoReplyGate gate;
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
    private final FlowEngine flows;

    public AutoReplyService(AiConfigService config, AgentBooking agentBooking, AppointmentService appointments, AutoReplyGate gate,
                            DailyLimit dailyLimit, AgentLine line,
                            LeadPrompts prompts, AgentRunner agent, ConversationAgent conversations, EmergencyAlert emergencies, ContactMessenger messenger,
                            ApplicationEventPublisher events, TransactionTemplate tx, JdbcTemplate jdbc, Clock clock, FlowEngine flows) {
        this.config = config;
        this.agentBooking = agentBooking;
        this.appointments = appointments;
        this.gate = gate;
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
        this.flows = flows;
    }

    /** Not in a transaction: the model call can take 30 seconds. Nothing is thrown once something may have been sent. */
    public void answer(UUID messageId) {
        Ready ready = config.readyToAutoReply().orElse(null);
        Waiting waiting = ready == null ? null : gate.check(messageId).orElse(null);
        if (waiting == null || waiting.overtaken() || dailyLimit.reached(ready.dailyTokenCap())) {
            return;
        }
        if (waiting.replies() >= ready.maxReplies()) {
            handOff(waiting, REPLY_LIMIT, ready.texts(), null);
            return;
        }
        Bookable bookable = bookable(waiting);
        AgentAnswer answer = ask(ready, waiting, bookable).orElse(null);
        if (answer == null) {
            return;
        }
        switch (answer.action()) {
            case REPLY -> reply(ready, waiting, messageId, bookable, answer);
            case BOOK -> book(ready, waiting, messageId, bookable, answer);
            case HANDOFF -> handOff(waiting, answer.reason(), ready.texts(), answer.language());
            case EMERGENCY -> emergency(waiting, answer.reply());
        }
    }

    /**
     * A reply, with the time it offers if it names one. The claim comes first, so a job that lost the message sends nothing and
     * stores nothing. A reply that offers no time ends the offer that was waiting.
     */
    private void reply(Ready ready, Waiting waiting, UUID messageId, Bookable bookable, AgentAnswer answer) {
        Offer offer = null;
        if (bookable != null && answer.slot() != null) {
            offer = bookable.offers().find(answer.slot()).orElse(null);
            if (offer == null) {
                // A code that is not on the list: the model made it up, so a person takes over
                handOff(waiting, BOOKING_REASON, ready.texts(), answer.language());
                return;
            }
        }
        if (!conversations.claim(waiting.conversationId(), messageId, waiting.owner(), ready.maxReplies())) {
            return;
        }
        if (bookable != null) {
            if (offer != null) {
                agentBooking.offer(waiting.conversationId(), offer);
            } else {
                agentBooking.clear(waiting.conversationId());
            }
        }
        send(waiting, offer == null ? answer.reply() : answer.reply() + "\n\n" + APPOINTMENT_LINE + offer.describe());
    }

    /**
     * The customer agreed to the pending time. The claim comes first, so one message books at most once. The appointment is
     * written before the confirmation is sent, and a refused time gets a handover instead of a confirmation.
     */
    private void book(Ready ready, Waiting waiting, UUID messageId, Bookable bookable, AgentAnswer answer) {
        Pending pending = bookable == null ? null : bookable.pending();
        if (pending == null) {
            handOff(waiting, BOOKING_REASON, ready.texts(), answer.language());
            return;
        }
        if (!conversations.claim(waiting.conversationId(), messageId, waiting.owner(), ready.maxReplies())) {
            return;
        }
        try {
            appointments.bookForAgent(waiting.dealId(), pending.doctorId(), pending.startAt());
        } catch (ApiException e) {
            log.info("The agent could not book for lead {}: {}", waiting.dealId(), e.code());
            agentBooking.clear(waiting.conversationId());
            handOff(waiting, BOOKING_REASON, ready.texts(), answer.language());
            return;
        }
        agentBooking.clear(waiting.conversationId());
        send(waiting, answer.reply() + "\n\n" + APPOINTMENT_LINE + pending.describe());
    }

    /** What the agent may book for this lead; null when the tenant has not turned booking on, or the lead cannot be read */
    private Bookable bookable(Waiting waiting) {
        try {
            if (!agentBooking.enabled()) {
                return null;
            }
            Lead lead = prompts.lead(waiting.dealId());
            return new Bookable(agentBooking.offersFor(lead.branchId()), agentBooking.pending(waiting.conversationId()));
        } catch (ApiException e) {
            log.warn("Booking not offered to lead {}: {}", waiting.dealId(), e.code());
            return null;
        }
    }

    /** Empty when the call failed, or its answer came too late */
    private Optional<AgentAnswer> ask(Ready ready, Waiting waiting, Bookable bookable) {
        try {
            line.takeCall();
            Lead lead = prompts.lead(waiting.dealId());
            var prompt = prompts.prompt(ready, lead, prompts.turns(lead), booking(bookable));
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

    /** The booking part of the prompt: the codes and the times they stand for, and the pending time in words */
    private static PromptBuilder.Booking booking(Bookable bookable) {
        if (bookable == null) {
            return null;
        }
        List<String> times = bookable.offers().offers().stream().map(o -> o.code() + " = " + o.describe()).toList();
        return new PromptBuilder.Booking(times, bookable.pending() == null ? null : bookable.pending().describe());
    }

    /** A newer text has its own job. Only an emergency is not dropped for it: that job may not see one. */
    private boolean tooLate(Waiting before, AgentAnswer answer) {
        Waiting now = gate.check(before.messageId()).orElse(null);
        return now == null || !Objects.equals(now.owner(), before.owner()) || (now.overtaken() && answer.action() != Action.EMERGENCY);
    }

    /**
     * A booking request starts the appointment flow, which asks the customer the branch, doctor, day and time. Only when no flow
     * can start does the lead go to a person, the pause first: it lets only one job send the text, and a failed send leaves the
     * lead with a person all the same.
     */
    private void handOff(Waiting waiting, String reason, AgentTexts texts, String fromModel) {
        if (BOOKING_REASON.equals(reason) && flows.startAppointment(waiting.dealId(), clock.instant())) {
            publish(waiting);
            return;
        }
        String text = texts.handover(language(waiting, texts, fromModel));
        if (conversations.handOff(waiting.conversationId(), waiting.owner(), reason)) {
            send(waiting, text);
        }
    }

    /** The language the customer chose, else the one the model named, else the one the agent last wrote in. Null: not known. */
    private String language(Waiting waiting, AgentTexts texts, String fromModel) {
        String chosen = prompts.lead(waiting.dealId()).language();
        if (chosen != null) {
            return chosen;
        }
        if (fromModel != null && !fromModel.equals("other")) {
            return fromModel;
        }
        return jdbc.queryForList("SELECT content_text FROM messages WHERE conversation_id = ? AND ai_generated ORDER BY created_at DESC LIMIT 20",
                String.class, waiting.conversationId()).stream().map(texts::languageOf).filter(Objects::nonNull).findFirst().orElse(null);
    }

    /** The people first, then the text: a failed send must not lose the alert */
    private void emergency(Waiting waiting, String text) {
        boolean ours = Boolean.TRUE.equals(tx.execute(status -> {
            if (!conversations.handOff(waiting.conversationId(), waiting.owner(), EmergencyAlert.REASON)) {
                return false;
            }
            emergencies.raise(waiting.dealId(), waiting.owner());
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
