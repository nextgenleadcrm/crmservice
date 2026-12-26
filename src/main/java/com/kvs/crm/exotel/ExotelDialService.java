package com.kvs.crm.exotel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.crm.channel.entity.WebhookEvent;
import com.kvs.crm.channel.repo.WebhookEventRepository;
import com.kvs.crm.contact.entity.Contact;
import com.kvs.crm.contact.service.ContactService;
import com.kvs.crm.inbox.entity.Conversation;
import com.kvs.crm.inbox.repo.ConversationRepository;
import com.kvs.crm.inbox.service.ConversationService;
import com.kvs.crm.routing.service.LoadCalculator;
import com.kvs.crm.routing.service.RepLoad;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.sales.service.LeadBranch;
import com.kvs.crm.sales.service.LeadService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Answers Exotel's Connect request: finds or opens the call's lead, routes it if nobody owns it, and returns the rep
 * numbers to ring, owner first, then the two least loaded reps who are in shift.
 */
@Service
public class ExotelDialService {

    static final int EXTRA_REPS = 2;

    private final JdbcTemplate jdbc;
    private final ContactService contacts;
    private final ConversationService conversations;
    private final ConversationRepository conversationRepository;
    private final LeadService leads;
    private final RoutingEngine routing;
    private final LoadCalculator loads;
    private final WebhookEventRepository events;
    private final ObjectMapper json;
    private final LeadBranch leadBranch;

    public ExotelDialService(LeadBranch leadBranch, JdbcTemplate jdbc, ContactService contacts, ConversationService conversations,
                             ConversationRepository conversationRepository, LeadService leads, RoutingEngine routing,
                             LoadCalculator loads, WebhookEventRepository events, ObjectMapper json) {
        this.leadBranch = leadBranch;
        this.jdbc = jdbc;
        this.contacts = contacts;
        this.conversations = conversations;
        this.conversationRepository = conversationRepository;
        this.leads = leads;
        this.routing = routing;
        this.loads = loads;
        this.events = events;
        this.json = json;
    }

    /** Digits only, so "+91 98xxx" and "91 98xxx" compare equal. */
    public static String digits(String number) {
        return number == null ? "" : number.replaceAll("[^0-9]", "");
    }

    /** Returns the comma-separated numbers Exotel should ring, in order. Empty when nobody can take the call. */
    @Transactional
    public String dialList(Map<String, String> params, Instant now) {
        Contact contact = contacts.findOrCreate(params.get("From"), null, null);
        // ExoPhones belong to the tenant: the caller's open lead decides the branch, else the first branch
        UUID branch = leadBranch.forContact(contact.getId());
        Conversation conversation = conversations.findOrCreate(contact.getId(), branch);
        LeadService.Opened opened = leads.open(contact, conversation.getId(), branch, "CALL", "+" + digits(params.get("To")), null);
        conversationRepository.flush(); // routing reads and writes these rows with plain SQL

        UUID dealId = opened.deal().getId();
        UUID owner = assignedTo(dealId);
        if (owner == null) {
            routing.route(dealId, Set.of(), "NEW", now);
            owner = assignedTo(dealId);
        }
        UUID ownerToSkip = owner;

        List<String> numbers = new ArrayList<>();
        if (owner != null) {
            addPhone(numbers, owner);
        }
        // Extra numbers come from the reps of the lead's number only, like the routing pool
        List<RepLoad> extras = loads.snapshot(now, opened.deal().getEntryNumber()).stream()
                .filter(r -> r.inShift() && r.underCapacity() && !r.userId().equals(ownerToSkip))
                .sorted(Comparator.comparingDouble(RepLoad::loadScore))
                .limit(EXTRA_REPS)
                .toList();
        for (RepLoad rep : extras) {
            addPhone(numbers, rep.userId());
        }

        WebhookEvent record = new WebhookEvent("EXOTEL", toJson(params));
        record.setProcessedAt(now);
        events.saveAndFlush(record);
        return String.join(",", numbers);
    }

    private UUID assignedTo(UUID dealId) {
        List<UUID> rows = jdbc.queryForList("SELECT assigned_to FROM deals WHERE id = ?", UUID.class, dealId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void addPhone(List<String> numbers, UUID rep) {
        List<String> rows = jdbc.queryForList("SELECT phone_e164 FROM common.users WHERE id = ?", String.class, rep);
        if (!rows.isEmpty() && rows.get(0) != null && !rows.get(0).isBlank() && !numbers.contains(rows.get(0))) {
            numbers.add(rows.get(0));
        }
    }

    private String toJson(Map<String, String> params) {
        try {
            return json.writeValueAsString(params);
        } catch (Exception e) {
            throw new IllegalStateException("Exotel parameters could not be stored", e);
        }
    }
}
