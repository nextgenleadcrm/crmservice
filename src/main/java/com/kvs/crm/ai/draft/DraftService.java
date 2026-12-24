package com.kvs.crm.ai.draft;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.ai.config.AiConfigService;
import com.kvs.crm.ai.config.AiConfigService.Ready;
import com.kvs.crm.ai.config.AiRateLimiter;
import com.kvs.crm.ai.draft.LeadConversation.Stored;
import com.kvs.crm.ai.knowledge.KnowledgeSearch;
import com.kvs.crm.ai.prompt.AgentAnswer;
import com.kvs.crm.ai.prompt.PromptBuilder;
import com.kvs.crm.ai.prompt.PromptBuilder.Situation;
import com.kvs.crm.ai.provider.AiPrompt.Turn;
import com.kvs.crm.ai.provider.AiProperties;
import com.kvs.crm.ai.usage.AgentRunner;
import com.kvs.crm.ai.usage.AiUsageLog.Call;
import com.kvs.crm.ai.usage.AiUsageLog.Mode;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Draft with AI (plan 21, phase 2): what the agent would answer to a lead's latest message, for the rep to edit and send. It
 * sends and stores nothing. It is the first call that shows the provider a patient's words, so it needs the admin's switch and
 * the India confirmation.
 */
@Service
public class DraftService {

    /**
     * {@code draft} is the text for the composer: the model's for REPLY, the hospital's emergency text for EMERGENCY, null for
     * HANDOFF, where a person has to write the answer. toString shows no text.
     */
    public record Draft(String action, String draft, String reason) {
        @Override
        public String toString() {
            return "Draft[" + action + ", " + reason + "]";
        }
    }

    private record Lead(String status, UUID conversationId, UUID branchId, String branch, String contactName, String phone, String ownerName) {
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

    public DraftService(AiConfigService config, AgentRunner agent, AiRateLimiter limiter, AiProperties props,
                        KnowledgeSearch knowledge, LeadAccess access, BusinessHours hours, JdbcTemplate jdbc, Clock clock) {
        this.config = config;
        this.agent = agent;
        this.limiter = limiter;
        this.props = props;
        this.knowledge = knowledge;
        this.access = access;
        this.hours = hours;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Not in a transaction: the model call can take 30 seconds */
    public Draft draft(UserRef caller, UUID dealId) {
        access.requireView(caller, dealId);
        Ready ready = config.requireLive();
        Lead lead = lead(dealId);
        if (!"open".equals(lead.status())) {
            throw ApiException.conflict("lead_closed", "This lead is closed.");
        }
        List<Turn> turns = LeadConversation.turns(latest(lead.conversationId()), Arrays.asList(lead.contactName(), lead.ownerName()), lead.phone());
        limiter.check("draft:" + caller.id(), props.draftPerMinute());
        limiter.check("draft-tenant:" + TenantContext.current().orElseThrow(), props.draftPerTenantPerMinute());

        Instant now = clock.instant();
        BusinessHours.Week week = hours.week();
        Situation situation = new Situation(lead.branch(), week.isOpen(now), week.describeOpening(now),
                knowledge.find(turns, lead.branchId()).texts());
        // No disclosure line: a person reads it, changes it and sends it as their own
        AgentAnswer answer = agent.ask(new Call(Mode.DRAFT, caller.id(), dealId), ready,
                PromptBuilder.build(ready.businessContext(), situation, turns), false);
        return new Draft(answer.action().name(), answer.reply(), answer.reason());
    }

    private Lead lead(UUID dealId) {
        return jdbc.query("SELECT d.status, d.conversation_id, d.branch_id, b.name AS branch, c.name AS contact, c.phone, u.name AS owner FROM deals d "
                        + "JOIN contacts c ON c.id = d.contact_id LEFT JOIN branch b ON b.id = d.branch_id "
                        + "LEFT JOIN common.users u ON u.id = d.assigned_to AND u.tenant_id = d.tenant_id WHERE d.id = ?",
                (rs, i) -> new Lead(rs.getString("status"), rs.getObject("conversation_id", UUID.class), rs.getObject("branch_id", UUID.class), rs.getString("branch"),
                        rs.getString("contact"), rs.getString("phone"), rs.getString("owner")), dealId)
                .stream().findFirst().orElseThrow(ApiException::notFound);
    }

    /** The latest messages, oldest first. A lead from a phone call has no conversation, and so none. */
    private List<Stored> latest(UUID conversationId) {
        return jdbc.query("SELECT * FROM (SELECT id, sender_type, content_type, content_text, created_at FROM messages WHERE conversation_id = ? "
                        + "AND status <> 'failed' ORDER BY created_at DESC, id DESC LIMIT ?) m ORDER BY created_at, id",
                (rs, i) -> new Stored(rs.getString("sender_type"), rs.getString("content_type"), rs.getString("content_text")),
                conversationId, props.contextMessages());
    }
}
