package com.kvs.crm.ai.autoreply;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.ai.config.AiConfigService;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.inbox.service.ConversationAgent;
import com.kvs.crm.notification.service.LiveEvent;
import com.kvs.crm.web.ApiException;
import com.kvs.crm.web.CurrentUser;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** The agent on one lead: what it did there, for everyone who sees the lead, and a manager's pause */
@RestController
@RequestMapping("/api/v1/leads/{id}/ai")
public class AutoReplyController {

    /** on: the tenant's switch. waiting: the agent would answer the next message. The reasons are codes; the web app has the words. */
    public record LeadAgent(boolean on, boolean waiting, int replies, boolean paused, String pausedReason, String handoffReason) {
    }

    private record Row(UUID conversationId, UUID owner, int replies, boolean paused, String pausedReason, String handoffReason) {
    }

    private final AiConfigService config;
    private final AutoReplyGate gate;
    private final ConversationAgent conversations;
    private final LeadAccess access;
    private final CurrentUser currentUser;
    private final ApplicationEventPublisher events;
    private final JdbcTemplate jdbc;

    public AutoReplyController(AiConfigService config, AutoReplyGate gate, ConversationAgent conversations, LeadAccess access,
                               CurrentUser currentUser, ApplicationEventPublisher events, JdbcTemplate jdbc) {
        this.config = config;
        this.gate = gate;
        this.conversations = conversations;
        this.access = access;
        this.currentUser = currentUser;
        this.events = events;
        this.jdbc = jdbc;
    }

    @GetMapping
    public LeadAgent state(@PathVariable UUID id, Principal principal) {
        access.requireView(currentUser.require(principal), id);
        return view(id);
    }

    @PostMapping("/pause")
    public LeadAgent pause(@PathVariable UUID id, Principal principal) {
        return change(id, principal, conversations::pause);
    }

    @PostMapping("/resume")
    public LeadAgent resume(@PathVariable UUID id, Principal principal) {
        return change(id, principal, conversations::resume);
    }

    private LeadAgent change(UUID id, Principal principal, Consumer<UUID> action) {
        UserRef caller = currentUser.require(principal);
        access.requireManager(caller);
        Row row = row(id);
        if (row.conversationId() == null) {
            throw ApiException.conflict("no_conversation", "This lead has no WhatsApp conversation.");
        }
        action.accept(row.conversationId());
        events.publishEvent(LiveEvent.toOwnerAndManagers(TenantContext.current().orElseThrow(), row.owner(), "lead.message",
                Map.of("dealId", id, "conversationId", row.conversationId())));
        return view(id);
    }

    private LeadAgent view(UUID id) {
        Row row = row(id);
        boolean on = config.autoReplyOn();
        return new LeadAgent(on, on && gate.waits(id), row.replies(), row.paused(), row.pausedReason(), row.handoffReason());
    }

    private Row row(UUID id) {
        return jdbc.query("SELECT d.conversation_id, d.assigned_to, c.ai_reply_count, c.ai_paused, c.ai_paused_reason, c.ai_handoff_reason "
                        + "FROM deals d LEFT JOIN conversations c ON c.id = d.conversation_id WHERE d.id = ?",
                (rs, i) -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3), rs.getBoolean(4), rs.getString(5), rs.getString(6)), id)
                .stream().findFirst().orElseThrow(ApiException::notFound);
    }
}
