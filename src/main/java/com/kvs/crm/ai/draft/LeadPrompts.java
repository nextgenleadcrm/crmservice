package com.kvs.crm.ai.draft;

import com.kvs.crm.ai.config.AiConfigService.Ready;
import com.kvs.crm.ai.draft.LeadConversation.Stored;
import com.kvs.crm.ai.knowledge.KnowledgeSearch;
import com.kvs.crm.ai.prompt.PromptBuilder;
import com.kvs.crm.ai.prompt.PromptBuilder.Situation;
import com.kvs.crm.ai.provider.AiPrompt;
import com.kvs.crm.ai.provider.AiPrompt.Turn;
import com.kvs.crm.ai.provider.AiProperties;
import com.kvs.crm.business.BusinessSettings;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Builds the prompt for a lead's latest message: for a rep's draft, for the agent's own reply, and for a flow's step */
@Component
public class LeadPrompts {

    /** toString shows no name or number */
    public record Lead(String status, UUID conversationId, UUID branchId, String branch, String contactName, String phone, String language,
                       String ownerName) {
        @Override
        public String toString() {
            return "Lead[" + status + ", " + conversationId + "]";
        }
    }

    private final KnowledgeSearch knowledge;
    private final BusinessHours hours;
    private final AiProperties props;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final BusinessSettings business;

    public LeadPrompts(KnowledgeSearch knowledge, BusinessHours hours, AiProperties props, JdbcTemplate jdbc, Clock clock,
                       BusinessSettings business) {
        this.knowledge = knowledge;
        this.hours = hours;
        this.props = props;
        this.jdbc = jdbc;
        this.clock = clock;
        this.business = business;
    }

    public Lead lead(UUID dealId) {
        return jdbc.query("SELECT d.status, d.conversation_id, d.branch_id, b.name AS branch, c.name AS contact, c.phone, c.language, u.name AS owner FROM deals d "
                        + "JOIN contacts c ON c.id = d.contact_id LEFT JOIN branch b ON b.id = d.branch_id "
                        + "LEFT JOIN common.users u ON u.id = d.assigned_to AND u.tenant_id = d.tenant_id WHERE d.id = ?",
                (rs, i) -> new Lead(rs.getString("status"), rs.getObject("conversation_id", UUID.class), rs.getObject("branch_id", UUID.class), rs.getString("branch"),
                        rs.getString("contact"), rs.getString("phone"), rs.getString("language"), rs.getString("owner")), dealId)
                .stream().findFirst().orElseThrow(ApiException::notFound);
    }

    /** What the model may see of the conversation. 409 no_messages or already_answered when there is nothing to answer. */
    public List<Turn> turns(Lead lead) {
        return LeadConversation.turns(latest(lead.conversationId()), Arrays.asList(lead.contactName(), lead.ownerName()), lead.phone());
    }

    public AiPrompt prompt(Ready ready, Lead lead, List<Turn> turns) {
        return prompt(ready, lead, turns, null);
    }

    /** With booking (docs/plans/21-ai-agents.md) when {@code booking} is not null: the bookable times and the pending one */
    public AiPrompt prompt(Ready ready, Lead lead, List<Turn> turns, PromptBuilder.Booking booking) {
        return PromptBuilder.build(business.profile().type(), ready.businessContext(), situation(lead, turns), turns, booking);
    }

    /** The prompt of a flow's step, with what the admin wrote for the step */
    public AiPrompt promptForStep(Ready ready, Lead lead, String instructions, List<Turn> turns) {
        return PromptBuilder.buildForStep(business.profile().type(), ready.businessContext(), situation(lead, turns), instructions, turns);
    }

    private Situation situation(Lead lead, List<Turn> turns) {
        Instant now = clock.instant();
        BusinessHours.Week week = hours.week();
        return new Situation(lead.language(), lead.branch(), week.isOpen(now), week.describeOpening(now), knowledge.find(turns, lead.branchId()).texts());
    }

    /** The latest messages, oldest first. A lead from a phone call has no conversation, and so none. */
    private List<Stored> latest(UUID conversationId) {
        return jdbc.query("SELECT * FROM (SELECT id, sender_type, content_type, content_text, created_at FROM messages WHERE conversation_id = ? "
                        + "AND status <> 'failed' ORDER BY created_at DESC, id DESC LIMIT ?) m ORDER BY created_at, id",
                (rs, i) -> new Stored(rs.getString("sender_type"), rs.getString("content_type"), rs.getString("content_text")),
                conversationId, props.contextMessages());
    }
}
