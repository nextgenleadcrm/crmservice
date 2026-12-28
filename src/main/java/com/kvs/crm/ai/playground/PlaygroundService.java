package com.kvs.crm.ai.playground;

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
    static final int MAX_CHARS = 2000;

    /** One message of the test chat: role is "user" (the customer) or "assistant" (the agent). toString shows no text. */
    public record ChatMessage(String role, String content) {
        @Override
        public String toString() {
            return "ChatMessage[" + role + "]";
        }
    }

    /** {@code branchId} and {@code language}: what the customer chose; null when they have not */
    public record ChatRequest(List<ChatMessage> messages, UUID branchId, String language) {
    }

    /** {@code knowledge}: the titles of the documents the agent was given */
    public record ChatAnswer(String action, String reply, String reason, String language, String outcome, List<String> knowledge) {
        @Override
        public String toString() {
            return "ChatAnswer[" + action + ", " + reason + ", " + outcome + "]";
        }
    }

    private final AiConfigService config;
    private final AgentRunner agent;
    private final AiRateLimiter limiter;
    private final AiProperties props;
    private final KnowledgeSearch knowledge;
    private final LeadAccess access;
    private final BusinessHours hours;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final BusinessSettings business;

    public PlaygroundService(AiConfigService config, AgentRunner agent, AiRateLimiter limiter, AiProperties props,
                             KnowledgeSearch knowledge, LeadAccess access, BusinessHours hours, JdbcTemplate jdbc, Clock clock,
                             BusinessSettings business) {
        this.config = config;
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
        AgentAnswer answer = agent.ask(new Call(Mode.PLAYGROUND, caller.id(), null), ready,
                PromptBuilder.build(business.profile().type(), ready.businessContext(), situation, turns), firstReply);
        // As in an automatic reply: the customer is told that a person will answer
        String reply = answer.action() == Action.HANDOFF ? ready.texts().handover(language != null ? language : answer.language()) : answer.reply();
        return new ChatAnswer(answer.action().name(), reply, answer.reason(), answer.language(), answer.outcome().name(),
                found.titles());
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
