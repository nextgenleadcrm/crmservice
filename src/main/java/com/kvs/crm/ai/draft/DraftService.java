package com.kvs.crm.ai.draft;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.ai.config.AiConfigService;
import com.kvs.crm.ai.config.AiConfigService.Ready;
import com.kvs.crm.ai.config.AiRateLimiter;
import com.kvs.crm.ai.draft.LeadPrompts.Lead;
import com.kvs.crm.ai.prompt.AgentAnswer;
import com.kvs.crm.ai.provider.AiPrompt.Turn;
import com.kvs.crm.ai.provider.AiProperties;
import com.kvs.crm.ai.usage.AgentRunner;
import com.kvs.crm.ai.usage.AiUsageLog.Call;
import com.kvs.crm.ai.usage.AiUsageLog.Mode;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.stereotype.Service;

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

    private final AiConfigService config;
    private final AgentRunner agent;
    private final AiRateLimiter limiter;
    private final AiProperties props;
    private final LeadPrompts prompts;
    private final LeadAccess access;

    public DraftService(AiConfigService config, AgentRunner agent, AiRateLimiter limiter, AiProperties props, LeadPrompts prompts, LeadAccess access) {
        this.config = config;
        this.agent = agent;
        this.limiter = limiter;
        this.props = props;
        this.prompts = prompts;
        this.access = access;
    }

    /** Not in a transaction: the model call can take 30 seconds */
    public Draft draft(UserRef caller, UUID dealId) {
        access.requireView(caller, dealId);
        Ready ready = config.requireLive();
        Lead lead = prompts.lead(dealId);
        if (!"open".equals(lead.status())) {
            throw ApiException.conflict("lead_closed", "This lead is closed.");
        }
        List<Turn> turns = prompts.turns(lead);
        limiter.check("draft:" + caller.id(), props.draftPerMinute());
        limiter.check("draft-tenant:" + TenantContext.current().orElseThrow(), props.draftPerTenantPerMinute());

        // No disclosure line: a person reads it, changes it and sends it as their own
        AgentAnswer answer = agent.ask(new Call(Mode.DRAFT, caller.id(), dealId), ready, prompts.prompt(ready, lead, turns), false);
        // Booking is not on for a rep's draft: a booking answer is a handover, and its text is not offered
        if (answer.action() == AgentAnswer.Action.BOOK) {
            return new Draft(AgentAnswer.Action.HANDOFF.name(), "", "booking");
        }
        return new Draft(answer.action().name(), answer.reply(), answer.reason());
    }
}
