package com.kvs.crm.ai.playground;

import com.kvs.crm.ai.booking.AgentBooking;
import com.kvs.crm.ai.booking.AgentBooking.Offer;
import com.kvs.crm.ai.booking.AgentBooking.Offers;
import com.kvs.crm.ai.booking.AgentBooking.Pending;
import com.kvs.crm.ai.config.AiConfigService;
import com.kvs.crm.ai.config.AiConfigService.Ready;
import com.kvs.crm.ai.config.AiRateLimiter;
import com.kvs.crm.business.BusinessSettings;
import com.kvs.crm.ai.knowledge.KnowledgeSearch;
import com.kvs.crm.ai.prompt.AgentAnswer;
import com.kvs.crm.ai.prompt.AgentAnswer.Action;
import com.kvs.crm.ai.prompt.PromptBuilder;
import com.kvs.crm.ai.prompt.PromptBuilder.Situation;
import com.kvs.crm.ai.provider.AiPrompt.Role;
import com.kvs.crm.ai.provider.AiPrompt.Turn;
import com.kvs.crm.ai.provider.AiProperties;
import com.kvs.crm.ai.usage.AgentRunner;
import com.kvs.crm.ai.usage.AiUsageLog.Call;
import com.kvs.crm.ai.usage.AiUsageLog.Mode;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.booking.service.WindowMessages;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The Playground: staff write as a customer and see what the agent would do. It uses the same prompt and checks the real agent
 * will, sends nothing on WhatsApp and stores only the usage counts. It works before the India confirmation, since staff type the text.
 */
@Service
public class PlaygroundService {

    static final int MAX_TURNS = 20;
    private static final String BOOKING_REASON = "booking";
    static final int MAX_CHARS = 2000;

    /** One message of the test chat: role is "user" (the customer) or "assistant" (the agent). toString shows no text. */
    public record ChatMessage(String role, String content) {
        @Override
        public String toString() {
            return "ChatMessage[" + role + "]";
        }
    }

    /**
     * A time the agent offered in this chat. Nothing is stored: the browser sends it back with the next message, so the
     * test can book it. The booking is only simulated.
     */
    public record PlayOffer(UUID doctorId, String doctorName, Instant startAt) {
        Pending toPending() {
            return new Pending(doctorId, doctorName, startAt, null);
        }
    }

    /**
     * {@code branchId} and {@code language}: what the customer chose; null when they have not. {@code pending}: the time the
     * agent offered last, which the customer may agree to; null when none
     */
    public record ChatRequest(List<ChatMessage> messages, UUID branchId, String language, PlayOffer pending) {
    }

    /**
     * {@code knowledge}: the titles of the documents the agent was given. {@code offer}: a time the agent offered in this
     * reply (the browser keeps it as pending), null when none. {@code booked}: the agent would book the pending time now
     */
    public record ChatAnswer(String action, String reply, String reason, String language, String outcome, List<String> knowledge,
                             PlayOffer offer, boolean booked) {
        @Override
        public String toString() {
            return "ChatAnswer[" + action + ", " + reason + ", " + outcome + "]";
        }
    }

    private final AiConfigService config;
    private final AgentBooking agentBooking;
    private final AgentRunner agent;
    private final AiRateLimiter limiter;
    private final AiProperties props;
    private final KnowledgeSearch knowledge;
    private final LeadAccess access;
    private final BusinessHours hours;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final BusinessSettings business;

    public PlaygroundService(AiConfigService config, AgentBooking agentBooking, AgentRunner agent, AiRateLimiter limiter, AiProperties props,
                             KnowledgeSearch knowledge, LeadAccess access, BusinessHours hours, JdbcTemplate jdbc, Clock clock,
                             BusinessSettings business) {
        this.config = config;
        this.agentBooking = agentBooking;
        this.agent = agent;
        this.limiter = limiter;
        this.props = props;
        this.knowledge = knowledge;
        this.access = access;
        this.hours = hours;
        this.jdbc = jdbc;
        this.clock = clock;
        this.business = business;
    }

    /** Not in a transaction: the model call can take 30 seconds */
    public ChatAnswer chat(UserRef caller, ChatRequest request) {
        access.requireManager(caller);
        List<Turn> turns = turns(request.messages());
        String branch = request.branchId() == null ? null : branchName(request.branchId());
        String language = request.language() == null || request.language().isBlank() ? null : request.language();
        if (language != null && !WindowMessages.LANGUAGES.contains(language)) {
            throw ApiException.badRequest("unknown_language", "Choose one of the languages.");
        }
        Ready ready = config.requireReady();
        limiter.check("playground:" + caller.id(), props.playgroundPerMinute());

        Instant now = clock.instant();
        BusinessHours.Week week = hours.week();
        KnowledgeSearch.Found found = knowledge.find(turns, request.branchId());
        Situation situation = new Situation(language, branch, week.isOpen(now), week.describeOpening(now), found.texts());
        boolean firstReply = turns.stream().noneMatch(t -> t.role() == Role.AGENT);
        // Booking follows the tenant's setting, as for a real customer; the offers are read but nothing is written
        boolean booking = agentBooking.enabled();
        Offers offers = booking ? agentBooking.offersFor(request.branchId()) : null;
        Pending pending = booking && request.pending() != null ? request.pending().toPending() : null;
        PromptBuilder.Booking bookingPart = booking
                ? new PromptBuilder.Booking(offers.offers().stream().map(o -> o.code() + " = " + o.describe()).toList(),
                        pending == null ? null : pending.describe())
                : null;
        AgentAnswer answer = agent.ask(new Call(Mode.PLAYGROUND, caller.id(), null), ready,
                PromptBuilder.build(business.profile().type(), ready.businessContext(), situation, turns, bookingPart), firstReply);
        return outcome(answer, ready, language, offers, pending, found.titles());
    }

    /** What the real agent would send, and what it would store (nothing here) */
    private ChatAnswer outcome(AgentAnswer answer, Ready ready, String language, Offers offers, Pending pending, List<String> titles) {
        String lang = language != null ? language : answer.language();
        Offer offer = null;
        String action = answer.action().name();
        String reason = answer.reason();
        String reply = answer.reply();
        boolean booked = false;
        switch (answer.action()) {
            case REPLY -> {
                if (offers != null && answer.slot() != null) {
                    offer = offers.find(answer.slot()).orElse(null);
                    if (offer == null) {
                        action = Action.HANDOFF.name();
                        reason = BOOKING_REASON;
                    }
                }
            }
            case BOOK -> {
                if (pending != null) {
                    booked = true;
                    reply = answer.reply() + "\n\nAppointment: " + pending.describe();
                } else {
                    action = Action.HANDOFF.name();
                    reason = BOOKING_REASON;
                }
            }
            default -> { }
        }
        if (offer != null) {
            reply = answer.reply() + "\n\nAppointment: " + offer.describe();
        }
        // As in an automatic reply: the customer is told that a person will answer
        if (Action.HANDOFF.name().equals(action)) {
            reply = ready.texts().handover(lang);
        }
        PlayOffer out = offer == null ? null : new PlayOffer(offer.doctorId(), offer.doctorName(), offer.startAt());
        return new ChatAnswer(action, reply, reason, answer.language(), answer.outcome().name(), titles, out, booked);
    }

    private static List<Turn> turns(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty() || messages.size() > MAX_TURNS) {
            throw ApiException.badRequest("bad_messages", "Send 1 to " + MAX_TURNS + " messages.");
        }
        List<Turn> turns = messages.stream().map(m -> {
            if (m == null || m.content() == null || m.content().isBlank() || m.content().length() > MAX_CHARS) {
                throw ApiException.badRequest("bad_messages", "Each message needs 1 to " + MAX_CHARS + " characters.");
            }
            return new Turn(switch (String.valueOf(m.role())) {
                case "user" -> Role.CUSTOMER;
                case "assistant" -> Role.AGENT;
                default -> throw ApiException.badRequest("bad_messages", "A message's role is user or assistant.");
            }, m.content().strip());
        }).toList();
        if (turns.get(turns.size() - 1).role() != Role.CUSTOMER) {
            throw ApiException.badRequest("bad_messages", "The last message must be the customer's.");
        }
        return turns;
    }

    private String branchName(UUID branchId) {
        return jdbc.query("SELECT name FROM branch WHERE id = ? AND active", (rs, i) -> rs.getString(1), branchId).stream().findFirst()
                .orElseThrow(() -> ApiException.badRequest("unknown_branch", "Choose one of your branches."));
    }
}
