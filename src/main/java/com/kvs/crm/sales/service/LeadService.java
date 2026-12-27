package com.kvs.crm.sales.service;

import com.kvs.crm.contact.entity.Contact;
import com.kvs.crm.inbox.service.ConversationAgent;
import com.kvs.crm.sales.entity.Deal;
import com.kvs.crm.sales.entity.Pipeline;
import com.kvs.crm.sales.entity.PipelineStage;
import com.kvs.crm.sales.repo.DealRepository;
import com.kvs.crm.sales.repo.PipelineRepository;
import com.kvs.crm.sales.repo.PipelineStageRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** The Leads pipeline: a contact's open lead, created at stage NEW when there is none. */
@Service
public class LeadService {

    static final String PIPELINE_CODE = "LEADS";
    static final String FIRST_STAGE = "NEW";
    static final String CONTACTED_STAGE = "CONTACTED";

    /** Whether open() made a new lead, or found the contact's open one */
    public record Opened(Deal deal, boolean created) {
    }

    private final PipelineRepository pipelines;
    private final PipelineStageRepository stages;
    private final DealRepository deals;
    private final ConversationAgent agent;
    private final CallbackTasks callbacks;

    public LeadService(PipelineRepository pipelines, PipelineStageRepository stages, DealRepository deals, ConversationAgent agent,
                       CallbackTasks callbacks) {
        this.agent = agent;
        this.callbacks = callbacks;
        this.pipelines = pipelines;
        this.stages = stages;
        this.deals = deals;
    }

    /** Returns the open lead, creating one at stage NEW if the contact has none. */
    public Deal openOrCreate(Contact contact, UUID conversationId, UUID branchId, String channel, String entryNumber, String source) {
        return open(contact, conversationId, branchId, channel, entryNumber, source).deal();
    }

    /**
     * As openOrCreate, and says whether the lead is new, so the caller knows when to route it. One open lead per contact
     * and branch: a customer who writes to another branch gets a second lead there.
     */
    public Opened open(Contact contact, UUID conversationId, UUID branchId, String channel, String entryNumber, String source) {
        Pipeline pipeline = leadsPipeline();
        Optional<Deal> existing = deals.findFirstByContactIdAndBranchIdAndPipelineIdAndStatus(contact.getId(), branchId, pipeline.getId(), "open");
        if (existing.isPresent()) {
            return new Opened(existing.get(), false);
        }
        PipelineStage first = stages.findByPipelineIdAndCode(pipeline.getId(), FIRST_STAGE)
                .orElseThrow(() -> new IllegalStateException("LEADS pipeline has no NEW stage"));
        Deal deal = new Deal();
        deal.setPipelineId(pipeline.getId());
        deal.setStageId(first.getId());
        deal.setContactId(contact.getId());
        deal.setConversationId(conversationId);
        deal.setTitle(contact.getName() != null && !contact.getName().isBlank() ? contact.getName() : contact.getPhone());
        deal.setBranchId(branchId);
        deal.setChannel(channel);
        deal.setEntryNumber(entryNumber);
        deal.setSource(source);
        // Flushed now: routing reads and updates this row with plain SQL in the same transaction
        Deal saved = deals.saveAndFlush(deal);
        if (conversationId != null) {
            agent.startOver(conversationId);
        }
        return new Opened(saved, true);
    }

    /**
     * A person's reply to the contact's open lead (or an answered call). The first one stamps first_response_at and moves
     * the lead from NEW to CONTACTED; every one ends the lead's call-backs made up to then.
     * Returns the lead's ID so the caller can stop its SLA clock. Empty when the contact has no open lead.
     */
    @Transactional
    public Optional<UUID> recordFirstResponse(UUID conversationId, Instant now) {
        if (conversationId == null) {
            return Optional.empty();
        }
        Pipeline pipeline = leadsPipeline();
        return deals.findFirstByConversationIdAndStatus(conversationId, "open").map(deal -> {
            if (deal.getFirstResponseAt() == null) {
                deal.setFirstResponseAt(now);
                PipelineStage fresh = stages.findByPipelineIdAndCode(pipeline.getId(), FIRST_STAGE)
                        .orElseThrow(() -> new IllegalStateException("LEADS pipeline has no NEW stage"));
                if (deal.getStageId().equals(fresh.getId())) {
                    PipelineStage contacted = stages.findByPipelineIdAndCode(pipeline.getId(), CONTACTED_STAGE)
                            .orElseThrow(() -> new IllegalStateException("LEADS pipeline has no CONTACTED stage"));
                    deal.setStageId(contacted.getId());
                }
                deal.setUpdatedAt(now);
                deals.saveAndFlush(deal);
            }
            callbacks.answered(deal.getId(), now);
            return deal.getId();
        });
    }

    private Pipeline leadsPipeline() {
        return pipelines.findByCode(PIPELINE_CODE)
                .orElseThrow(() -> new IllegalStateException("Tenant has no LEADS pipeline (run the database scripts)"));
    }
}
