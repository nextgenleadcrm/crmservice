package com.kvs.crm.ai.playground;

import com.kvs.crm.ai.config.AiConfigService;
import com.kvs.crm.ai.config.AiConfigService.Ready;
import com.kvs.crm.ai.config.AiRateLimiter;
import com.kvs.crm.ai.prompt.AgentAnswer;
import com.kvs.crm.ai.prompt.AnswerReader;
import com.kvs.crm.ai.prompt.PromptBuilder;
import com.kvs.crm.ai.prompt.PromptBuilder.Situation;
import com.kvs.crm.ai.provider.AiCallException;
import com.kvs.crm.ai.provider.AiGateway;
import com.kvs.crm.ai.provider.AiPrompt.Role;
import com.kvs.crm.ai.provider.AiPrompt.Turn;
import com.kvs.crm.ai.provider.AiProperties;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The Playground: staff write as a customer and see what the agent would do. It uses the same prompt and checks the real agent
 * will, sends nothing on WhatsApp and stores nothing. It works before the India confirmation, since staff type the text.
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

    public record ChatRequest(List<ChatMessage> messages, UUID branchId) {
    }

    public record ChatAnswer(String action, String reply, String reason, String language, String outcome) {
        @Override
        public String toString() {
            return "ChatAnswer[" + action + ", " + reason + ", " + outcome + "]";
        }
    }

    private final AiConfigService config;
    private final AiGateway gateway;
    private final AnswerReader reader;
    private final AiRateLimiter limiter;
    private final AiProperties props;
    private final LeadAccess access;
    private final BusinessHours hours;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public PlaygroundService(AiConfigService config, AiGateway gateway, AnswerReader reader, AiRateLimiter limiter, AiProperties props,
                             LeadAccess access, BusinessHours hours, JdbcTemplate jdbc, Clock clock) {
        this.config = config;
        this.gateway = gateway;
        this.reader = reader;
        this.limiter = limiter;
        this.props = props;
        this.access = access;
        this.hours = hours;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Not in a transaction: the model call can take 30 seconds */
    public ChatAnswer chat(UserRef caller, ChatRequest request) {
        access.requireManager(caller);
        List<Turn> turns = turns(request.messages());
        String branch = request.branchId() == null ? null : branchName(request.branchId());
        Ready ready = config.requireReady();
        limiter.check(caller.id(), props.playgroundPerMinute());

        Instant now = clock.instant();
        BusinessHours.Week week = hours.week();
        Situation situation = new Situation(branch, week.isOpen(now), week.describeOpening(now), List.of());
        boolean firstReply = turns.stream().noneMatch(t -> t.role() == Role.AGENT);
        try {
            AgentAnswer answer = reader.read(
                    gateway.generate(ready.connection(), PromptBuilder.build(ready.businessContext(), situation, turns)),
                    ready.texts(), firstReply);
            return new ChatAnswer(answer.action().name(), answer.reply(), answer.reason(), answer.language(), answer.outcome().name());
        } catch (AiCallException e) {
            // Never 401: the web app would take it for its own sign-in having ended
            throw new ApiException(HttpStatus.BAD_GATEWAY, e.code().id(), e.code().text());
        }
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
