package com.kvs.crm.automation.service;

import com.kvs.crm.auth.service.BranchService;
import com.kvs.crm.channel.service.TemplateVariableService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.automation.service.FlowLogic.Fallback;
import com.kvs.crm.automation.service.FlowLogic.Policy;
import com.kvs.crm.booking.service.AppointmentService;
import com.kvs.crm.booking.service.SlotMath;
import com.kvs.crm.booking.service.SlotService;
import com.kvs.crm.channel.service.ContactMessenger;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.contact.service.OptOutService;
import com.kvs.crm.inbox.service.ConversationAgent;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.sales.service.LeadBranch;
import com.kvs.crm.web.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Runs WhatsApp flows (plan 16): walks a customer through a flow's steps, stopping at each step that waits for a tap,
 * and hands the lead to routing at the end. One ACTIVE run per contact (a partial unique index). Callers hold the
 * sender's advisory lock (WhatsAppInboundProcessor), so two messages from one customer are applied in order.
 *
 * Steps (flow_node.node_type): start, send_message, send_buttons, send_list (static rows, or rows from products,
 * doctors or branches), collect_input, ai_reply, condition, set_field, route, end. Edges are node keys in each step's config.
 *
 * Typed answers (collect_input): the step sends its question and waits for a text message, which is trimmed, checked
 * (min_length, and the field's own limit: lead.size 40, lead.address 300) and saved to save_to. A tap, a photo or a text
 * that fails the check is an unknown reply (the flow's policy re-asks, then routes). The run events hold the field and the
 * length of the text, never the text itself: an address is personal data.
 *
 * AI step (ai_reply, plan 21 phase 5): waits for texts, and the AI agent answers each one (ai/flow/FlowReplyJob, which comes back
 * to agentReplied or agentHandedOff). It goes on by next when the customer is done or after maxTurns answers, and by handoff_next
 * when a person is needed, a file came, or the agent is not available.
 *
 * Hand-over: start_flow ends this run (COMPLETED, "handed_over") and starts a run of another ACTIVE flow for the same lead, so a
 * flow can be split (an outside-hours flow hands to Lead intake, which hands a buyer to Product sale). The new run's vars hold
 * handed_from and hops, and a chain stops after MAX_HAND_OVERS so two flows can never hand over to each other for ever. A target
 * that is missing, not active, the same flow, or one hand-over too many routes the lead to a rep.
 *
 * Booking (docs/plans/08, Phase 4, built in flows): the lists "days" and "slots" offer the lead's doctor's free days and times
 * (the chosen day and time are kept in the run's vars, as vars.day and vars.slot, with vars.page for "More times"), and
 * book_appointment books the chosen time. {{appointment.datetime}} and {{appointment.doctor}} name the booking in a message.
 *
 * Calls and templates (Phase 3): ask_call_permission sends WhatsApp's "may we call you?" request inside the 24-hour window, and
 * the approved call-permission template outside it; wait_call_permission waits for the answer (call_permission:accept or :reject)
 * and follows accept_next or reject_next. On accept the lead gets an owner (it is routed if it has none) and the owner a CALLBACK
 * task due now. send_template sends an approved template by name (config template, language), with its variables filled from the
 * lead, and moves on: the only message that can go outside the window.
 *
 * Starts: a new lead (startNewLead), a tap on a template's quick-reply button by a contact with an open lead
 * (startFromTemplateTap: an ACTIVE TEMPLATE_REPLY flow whose trigger_config.buttons holds the button's text), and a rep
 * (startForLead: an ACTIVE MANUAL flow, inside the 24-hour window). Each replaces the contact's current run (TAKEN_OVER).
 *
 * Business hours: a condition on business.open ("true" while the tenant is open) and the text fields
 * {{business.hours}} and {{business.opening}} let a flow send the after-hours reply itself (the after_hours_text step of
 * Lead intake). A flow with such a condition takes that reply over from WhatsAppInboundProcessor (handlesAfterHours).
 */
@Slf4j
@Service
public class FlowEngine {

    /** Most steps run for one customer message; the validator refuses longer chains (plan 16) */
    static final int MAX_STEPS = 25;
    static final int MAX_LIST_ROWS = 10;
    /**
     * A doctor is of the lead's product when the doctor's speciality, written as a code (lower case, other characters
     * joined by hyphens, as Settings makes a product code: "General physician" is "general-physician"), is the product's
     * code. Joined to the lead's deal as x; the doctor's branch is checked beside it.
     */
    static final String DOCTOR_OF_PRODUCT = "trim(both '-' from regexp_replace(lower(d.speciality), '[^a-z0-9]+', '-', 'g')) = x.product";
    /**
     * The doctors a flow offers a lead, and accepts as its doctor: those of the lead's product, or every active doctor of
     * its branch while the lead has no product (a flow that asks no product question, as the booking path of Lead
     * intake). Used by the doctors list and by lead.doctor only; count.doctors and the bot keep DOCTOR_OF_PRODUCT.
     */
    static final String DOCTOR_FOR_LEAD = "(COALESCE(x.product, '') = '' OR " + DOCTOR_OF_PRODUCT + ")";
    /** A list holds 10 rows: with more times than fit, 9 show and the 10th row is "More times" */
    static final int SLOTS_PER_PAGE = MAX_LIST_ROWS - 1;
    static final int DAYS_AHEAD = 14;
    /** Hand-overs one customer can go through in a row (outside hours → Lead intake → Product sale is two) */
    static final int MAX_HAND_OVERS = 3;
    static final String MORE_TIMES = "more:";
    /** How long after a run ended a tap on its menu is still answered (IF-0001): WhatsApp's customer window */
    static final Duration RESUME_WINDOW = Duration.ofHours(24);
    /** The one reply to a tap on an old menu that can't resume its run (IF-0001) */
    static final String STALE_TAP_TEXT = "Thanks! Our team will reply to you here soon.";
    static final String STALE_TAP_TEXT_HI = "धन्यवाद! हमारी टीम जल्द ही यहाँ आपको जवाब देगी।";
    static final DateTimeFormatter DAY_TITLE = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH);
    static final DateTimeFormatter TIME_TITLE = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH);
    static final int BUTTON_TITLE_MAX = 20;
    static final int ROW_TITLE_MAX = 24;
    /** The reply ids WhatsAppInboundProcessor gives a call-permission answer and a tap on a template's quick-reply button */
    static final String CALL_ACCEPT = "call_permission:accept";
    static final String CALL_REJECT = "call_permission:reject";
    public static final String TEMPLATE_BUTTON = "template_button:";
    static final String DEFAULT_CALL_TEXT = "May we call you on WhatsApp?";
    /** Meta's error when a business has asked one customer for call permission too often; a connected call resets it */
    static final String META_CALL_LIMIT = "138009";
    static final String CALL_LIMIT = "call_permission_limit";
    /** The longest typed answer each field of collect_input keeps (LeadStageService.setOrder has the same limits) */
    static final Map<String, Integer> INPUT_MAX = Map.of("lead.size", 40, "lead.address", 300);
    /** The longest typed answer kept in a run variable (vars.<name>) */
    static final int INPUT_VAR_MAX = 300;

    /** The most messages one ai_reply step answers, and the number when the step has none */
    static final int AI_TURNS_MAX = 5;
    static final int AI_TURNS_DEFAULT = 3;
    /** The run variable that counts the answers of the ai_reply step the run stands at */
    private static final String AI_TURNS = "ai_turns";
    /** Our own words for a kind of message we don't support, as WhatsAppInboundProcessor stores them */
    private static final Pattern OWN_WORDS = Pattern.compile("^\\[[a-z_]+ message]$");

    /** How a run ended up after advancing */
    enum Outcome { WAITING, ROUTED, COMPLETED, FAILED }

    record Flow(UUID id, int version, String entryKey, Policy policy) {
    }

    record Node(String key, String type, JsonNode config) {
    }

    record Run(UUID id, UUID flowId, UUID contactId, UUID dealId, String currentKey, int reprompts) {
    }

    /** One option the customer can tap: its reply id, label, the value it saves, and the step it leads to */
    record Option(String replyId, String title, String value, String next) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ContactMessenger messenger;
    private final RoutingEngine routing;
    private final LeadBranch leadBranch;
    private final BusinessHours hours;
    private final SlotService slotService;
    private final AppointmentService appointments;
    private final Clock clock;
    private final TemplateService templates;
    private final FlowMedia media;
    private final ConversationAgent conversations;
    private final ApplicationEventPublisher events;

    public FlowEngine(JdbcTemplate jdbc, ObjectMapper json, ContactMessenger messenger, RoutingEngine routing, LeadBranch leadBranch,
                      BusinessHours hours, SlotService slotService, AppointmentService appointments, Clock clock, TemplateService templates,
                      FlowMedia media, ConversationAgent conversations, ApplicationEventPublisher events) {
        this.conversations = conversations;
        this.events = events;
        this.media = media;
        this.jdbc = jdbc;
        this.json = json;
        this.messenger = messenger;
        this.routing = routing;
        this.leadBranch = leadBranch;
        this.hours = hours;
        this.slotService = slotService;
        this.appointments = appointments;
        this.clock = clock;
        this.templates = templates;
    }

    // ===== Entry points =====

    /**
     * Starts the active new-lead flow for a lead just created. Returns false when there is no such flow, or when the
     * flow failed before routing: the caller then routes the lead at once (as with the bot).
     */
    public boolean startNewLead(UUID contactId, UUID dealId, UUID conversationId, Instant now) {
        Flow flow = newLeadFlow(dealId).orElse(null);
        if (flow == null || flow.entryKey() == null) {
            return false;
        }
        // A new lead replaces whatever this customer was going through
        Outcome outcome = startRun(flow, contactId, dealId, "new_lead", Map.of(), now, false);
        return outcome != Outcome.FAILED;
    }

    /**
     * A tap on a template's quick-reply button (its text) by a contact with an open lead: starts the ACTIVE TEMPLATE_REPLY flow
     * that lists this button, the lead's branch's own first. Returns false when no flow takes it. A tap that opens a new lead
     * gets the new-lead flow instead (WhatsAppInboundProcessor), so every new lead still reaches a rep.
     */
    public boolean startFromTemplateTap(UUID contactId, String buttonText, Instant now) {
        String tapped = FlowLogic.tapText(buttonText);
        if (tapped.isEmpty()) {
            return false;
        }
        List<UUID> deals = jdbc.queryForList("SELECT id FROM deals WHERE contact_id = ? AND status = 'open' ORDER BY created_at DESC LIMIT 1",
                UUID.class, contactId);
        if (deals.isEmpty()) {
            return false;
        }
        UUID dealId = deals.get(0);
        for (Map<String, Object> row : jdbc.queryForList("SELECT id, trigger_config::text AS tc FROM flow WHERE status = 'ACTIVE' "
                + "AND trigger_type = 'TEMPLATE_REPLY' AND (branch_id IS NULL OR branch_id = (SELECT branch_id FROM deals WHERE id = ?)) "
                + "ORDER BY branch_id NULLS LAST, created_at", dealId)) {
            if (FlowLogic.tapButtons(tree((String) row.get("tc"))).contains(tapped)) {
                Flow flow = flow((UUID) row.get("id"));
                if (flow.entryKey() == null) {
                    return false;
                }
                startRun(flow, contactId, dealId, "template_reply", Map.of("tapped", buttonText.trim()), now, true);
                return true;
            }
        }
        return false;
    }

    /**
     * A rep starts an ACTIVE MANUAL flow for a lead (FlowService.startForLead checks access, the flow, the lead and the window).
     * The customer's current run, if any, ends as TAKEN_OVER. Returns the new run's id, or null when another delivery started
     * a run at the same moment.
     */
    public UUID startForLead(UUID flowId, UUID dealId, UUID startedBy, Instant now) {
        UUID contactId = jdbc.queryForObject("SELECT contact_id FROM deals WHERE id = ?", UUID.class, dealId);
        startRun(flow(flowId), contactId, dealId, "rep_started", Map.of("startedBy", startedBy.toString()), now, true);
        List<UUID> runs = jdbc.queryForList("SELECT id FROM flow_run WHERE contact_id = ? AND status <> 'TAKEN_OVER' AND flow_id = ? "
                + "ORDER BY started_at DESC LIMIT 1", UUID.class, contactId, flowId);
        return runs.isEmpty() ? null : runs.get(0);
    }

    /**
     * The AI agent's booking request: starts the ACTIVE appointment flow for the lead's language (4a Hindi, 4b Nepali, 4c
     * English and any other language), the lead's branch's own first. Returns false when no such flow can start, so the caller
     * hands the lead to a person. A failed first step routes the lead, as for any run.
     */
    public boolean startAppointment(UUID dealId, Instant now) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT d.contact_id, d.branch_id, c.language FROM deals d "
                + "JOIN contacts c ON c.id = d.contact_id WHERE d.id = ?", dealId);
        if (rows.isEmpty()) {
            return false;
        }
        Map<String, Object> row = rows.get(0);
        String language = (String) row.get("language");
        String prefix = switch (language == null ? "" : language) {
            case "hi" -> "4a.";
            case "ne" -> "4b.";
            default -> "4c.";
        };
        List<UUID> flows = jdbc.queryForList("SELECT id FROM flow WHERE status = 'ACTIVE' AND trigger_type = 'MANUAL' "
                + "AND name LIKE ? AND (branch_id IS NULL OR branch_id = ?) ORDER BY branch_id NULLS LAST, created_at LIMIT 1",
                UUID.class, prefix + "%", row.get("branch_id"));
        if (flows.isEmpty()) {
            return false;
        }
        Flow flow = flow(flows.get(0));
        if (flow.entryKey() == null) {
            return false;
        }
        Outcome outcome = startRun(flow, (UUID) row.get("contact_id"), dealId, "ai_booking", Map.of(), now, true);
        return outcome != Outcome.FAILED;
    }

    /** Whether the lead's conversation had a customer message in the last 24 hours (free-form messages are allowed) */
    public boolean windowOpen(UUID dealId, Instant now) {
        List<Timestamp> last = jdbc.queryForList("SELECT c.last_inbound_at FROM deals d JOIN conversations c ON c.id = d.conversation_id "
                + "WHERE d.id = ?", Timestamp.class, dealId);
        return !last.isEmpty() && last.get(0) != null && last.get(0).toInstant().isAfter(now.minus(Duration.ofHours(24)));
    }

    /**
     * Starts a run of the flow for the lead, ending the contact's current run first (reason: why this run starts). The STARTED
     * event holds the flow version, the reason and extra (who started it, which button). routeOnFailure: a failed first step
     * routes the lead (a new lead leaves that to its caller).
     */
    private Outcome startRun(Flow flow, UUID contactId, UUID dealId, String reason, Map<String, String> extra, Instant now, boolean routeOnFailure) {
        for (Run old : activeRuns("contact_id = ?", contactId)) {
            event(old, "TAKEN_OVER", old.currentKey(), Map.of("reason", reason));
            end(old, "TAKEN_OVER", reason, now);
        }
        UUID runId;
        try {
            runId = jdbc.queryForObject("INSERT INTO flow_run (tenant_id, flow_id, flow_version, contact_id, deal_id, current_node_key, "
                            + "started_at, last_advanced_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id", UUID.class,
                    tenant(), flow.id(), flow.version(), contactId, dealId, flow.entryKey(), Timestamp.from(now), Timestamp.from(now));
        } catch (DuplicateKeyException e) {
            // Another delivery started a run for this customer at the same moment: that one goes on
            return Outcome.WAITING;
        }
        Run run = new Run(runId, flow.id(), contactId, dealId, flow.entryKey(), 0);
        Map<String, Object> started = new HashMap<>(extra);
        started.put("flowVersion", flow.version());
        if (!"new_lead".equals(reason)) {
            started.put("trigger", reason);
        }
        event(run, "STARTED", flow.entryKey(), started);
        Outcome outcome = advance(run, flow, nodes(flow.id()), flow.entryKey(), now, routeOnFailure);
        // After the first step: the counter row stays locked until this transaction ends, and the step calls Meta, so
        // bumping it first made every new lead in a burst wait for the one before it (load test 12 Dec 2026)
        jdbc.update("UPDATE flow SET run_count = run_count + 1, last_run_at = ? WHERE id = ?", Timestamp.from(now), flow.id());
        return outcome;
    }

    /**
     * A customer message for a contact in a flow. replyId is the button or list row tapped, or null for free text.
     * Returns false when the contact has no active run, so the caller can try the bot.
     */
    public boolean onCustomerReply(UUID contactId, String replyId, Instant now) {
        return onCustomerReply(contactId, replyId, null, now);
    }

    /**
     * A customer message for a contact in a flow: replyId is the button or row tapped (or null), text is the typed text of a
     * plain text message (or null). Returns false when the contact has no active run, so the caller can try the bot.
     */
    public boolean onCustomerReply(UUID contactId, String replyId, String text, Instant now) {
        if (replyId != null && replyId.startsWith(TEMPLATE_BUTTON)
                && startFromTemplateTap(contactId, replyId.substring(TEMPLATE_BUTTON.length()), now)) {
            return true; // the tap starts a template-reply flow, in place of the run the contact was in
        }
        Run run = activeRuns("contact_id = ?", contactId).stream().findFirst().orElse(null);
        if (run == null) {
            // IF-0001: a tap on a menu whose run has already ended
            return replyId != null && lateTap(contactId, replyId, text, now);
        }
        Flow flow = flow(run.flowId());
        Map<String, Node> nodes = nodes(run.flowId());
        Node node = nodes.get(run.currentKey());
        if (node == null) {
            // The step was removed by an edit since the run reached it
            end(run, "ROUTED", "flow_changed", now);
            routeLead(run.dealId(), now);
            return true;
        }
        if (MORE_TIMES.equals(replyId) && "slots".equals(node.config().path("source").asText())) {
            // "More times": the same question again, one page on
            event(run, "REPLY", node.key(), payload("replyId", replyId, "page", "next"));
            saveVar(run, "page", String.valueOf(page(run) + 1));
            jdbc.update("UPDATE flow_run SET reprompt_count = 0 WHERE id = ?", run.id());
            advance(run, flow, nodes, node.key(), now, true);
            return true;
        }
        if ("wait_call_permission".equals(node.type())) {
            boolean accept = CALL_ACCEPT.equals(replyId);
            if (accept || CALL_REJECT.equals(replyId)) {
                event(run, "REPLY", node.key(), Map.of("answer", accept ? "accept" : "reject"));
                if (accept) {
                    callbackTask(run, now);
                }
                jdbc.update("UPDATE flow_run SET reprompt_count = 0 WHERE id = ?", run.id());
                advance(run, flow, nodes, node.config().path(accept ? "accept_next" : "reject_next").asText(null), now, true);
                return true;
            }
            event(run, "REPLY", node.key(), payload("replyId", replyId, "matched", "false"));
            return fallback(run, flow, nodes, node, now);
        }
        if ("collect_input".equals(node.type())) {
            String answer = typedAnswer(node.config(), replyId, text);
            if (answer != null) {
                String field = node.config().path("save_to").asText("");
                // The field and the length only: the text (an address) stays in the conversation, not in the run's log
                event(run, "REPLY", node.key(), Map.of("field", field, "length", answer.length()));
                save(run, field, answer, now, true);
                jdbc.update("UPDATE flow_run SET reprompt_count = 0 WHERE id = ?", run.id());
                advance(run, flow, nodes, node.config().path("next").asText(null), now, true);
                return true;
            }
            event(run, "REPLY", node.key(), payload("typed", text != null && replyId == null, "matched", "false"));
            return fallback(run, flow, nodes, node, now);
        }
        if ("ai_reply".equals(node.type())) {
            return atAgentStep(run, flow, nodes, node, replyId, text, now);
        }
        Option picked = replyId == null ? null : options(node, run).stream()
                .filter(o -> optionMatches(node, o, replyId)).findFirst().orElse(null);
        if (picked != null) {
            String value = valueOf(node, picked, replyId);
            event(run, "REPLY", node.key(), payload("replyId", replyId, "value", value));
            String field = node.config().path("save_to").asText(null);
            if (field != null) {
                save(run, field, value, now);
            }
            jdbc.update("UPDATE flow_run SET reprompt_count = 0 WHERE id = ?", run.id());
            advance(run, flow, nodes, picked.next(), now, true);
            return true;
        }
        event(run, "REPLY", node.key(), payload("replyId", replyId, "matched", "false"));
        return fallback(run, flow, nodes, node, now);
    }

    /** An answer the step did not understand: the flow's policy ignores it, asks again, ends the run or routes the lead */
    private boolean fallback(Run run, Flow flow, Map<String, Node> nodes, Node node, Instant now) {
        Fallback action = FlowLogic.decide(flow.policy(), run.reprompts());
        event(run, "FALLBACK", node.key(), Map.of("action", action.name()));
        switch (action) {
            case IGNORE -> { }
            case REPROMPT -> {
                jdbc.update("UPDATE flow_run SET reprompt_count = reprompt_count + 1 WHERE id = ?", run.id());
                advance(run, flow, nodes, node.key(), now, true);
            }
            case END -> end(run, "COMPLETED", "unknown_reply", now);
            case ROUTE -> {
                end(run, "ROUTED", "unknown_reply", now);
                routeLead(run.dealId(), now);
            }
        }
        return true;
    }

    /**
     * A tap that arrives after the contact's latest run ended (bug IF-0001: the WhatsApp buttons stay tappable after a
     * timeout). Only for a run that ended in the last RESUME_WINDOW, on a lead that is still open, with no rep message
     * since the run ended (a rep who wrote answers the customer, not the flow).
     * <ul>
     *   <li>The run timed out on a menu (buttons or a fixed list), its flow is unchanged and the tap is one of that menu's
     *   options: the run is reopened and handles the tap as if it had come in time.</li>
     *   <li>Otherwise, a tap on any other menu of that flow: one short reply per run, saying the team will answer.</li>
     * </ul>
     * Returns whether the tap was handled.
     */
    private boolean lateTap(UUID contactId, String replyId, String text, Instant now) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT r.id, r.flow_id, r.deal_id, r.status, r.current_node_key, r.ended_at, "
                        + "r.flow_version = f.version AS same_version FROM flow_run r "
                        + "JOIN flow f ON f.id = r.flow_id JOIN deals d ON d.id = r.deal_id "
                        + "WHERE r.contact_id = ? AND d.status = 'open' ORDER BY r.started_at DESC LIMIT 1", contactId);
        if (rows.isEmpty()) {
            return false;
        }
        Map<String, Object> last = rows.get(0);
        Timestamp ended = (Timestamp) last.get("ended_at");
        if (ended == null || ended.toInstant().isBefore(now.minus(RESUME_WINDOW))) {
            return false;
        }
        UUID dealId = (UUID) last.get("deal_id");
        Boolean repWrote = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM messages m JOIN deals d ON d.conversation_id = m.conversation_id "
                + "WHERE d.id = ? AND m.sender_type = 'agent' AND m.created_at > ?)", Boolean.class, dealId, ended);
        if (Boolean.TRUE.equals(repWrote)) {
            return false;
        }
        Run run = new Run((UUID) last.get("id"), (UUID) last.get("flow_id"), contactId, dealId,
                (String) last.get("current_node_key"), 0);
        Map<String, Node> nodes = nodes(run.flowId());
        Node node = run.currentKey() == null ? null : nodes.get(run.currentKey());
        boolean sameMenu = "TIMED_OUT".equals(last.get("status")) && Boolean.TRUE.equals(last.get("same_version"))
                && node != null && fixedMenu(node) && offers(node, run, replyId);
        if (sameMenu && reopen(run, now)) {
            event(run, "RESUMED", node.key(), payload("replyId", replyId, "afterSeconds",
                    String.valueOf(Duration.between(ended.toInstant(), now).toSeconds())));
            return onCustomerReply(contactId, replyId, text, now);
        }
        boolean flowTap = nodes.values().stream().anyMatch(n -> fixedMenu(n) && offers(n, run, replyId));
        Integer acknowledged = jdbc.queryForObject("SELECT count(*) FROM flow_run_event WHERE run_id = ? AND event_type = 'STALE_TAP'",
                Integer.class, run.id());
        if (!flowTap || acknowledged == null || acknowledged > 0) {
            return false;
        }
        String body = "hi".equals(contactLanguage(contactId)) ? STALE_TAP_TEXT_HI : STALE_TAP_TEXT;
        String metaId;
        try {
            metaId = messenger.sendText(contactId, body);
        } catch (RuntimeException e) {
            log.warn("Flow could not answer a late tap: {}", e.getMessage());
            return false;
        }
        record(run, "text", body, metaId, now);
        event(run, "STALE_TAP", run.currentKey(), payload("replyId", replyId, "status", String.valueOf(last.get("status"))));
        return true;
    }

    /** Buttons or a fixed list: the options a late tap can still mean the same thing (data lists such as slots go stale) */
    private static boolean fixedMenu(Node node) {
        return "send_buttons".equals(node.type())
                || ("send_list".equals(node.type()) && "static".equals(node.config().path("source").asText("static")));
    }

    private boolean offers(Node node, Run run, String replyId) {
        return options(node, run).stream().anyMatch(o -> o.replyId().equals(replyId));
    }

    /** Makes a timed-out run active again, unless the contact has started another run since */
    private boolean reopen(Run run, Instant now) {
        return jdbc.update("UPDATE flow_run SET status = 'ACTIVE', end_reason = NULL, ended_at = NULL, reprompt_count = 0, "
                + "last_advanced_at = ? WHERE id = ? AND status = 'TIMED_OUT' "
                + "AND NOT EXISTS (SELECT 1 FROM flow_run o WHERE o.contact_id = ? AND o.status = 'ACTIVE')",
                Timestamp.from(now), run.id(), run.contactId()) == 1;
    }

    /** Ends the runs that waited longer than their flow's timeout, and routes their leads. Returns how many. */
    public int expireStale(Instant now) {
        List<Map<String, Object>> waiting = jdbc.queryForList("SELECT r.id, f.fallback_policy::text AS policy, r.last_advanced_at "
                + "FROM flow_run r JOIN flow f ON f.id = r.flow_id WHERE r.status = 'ACTIVE'");
        int ended = 0;
        for (Map<String, Object> row : waiting) {
            Policy policy = Policy.of(tree((String) row.get("policy")));
            Instant last = ((Timestamp) row.get("last_advanced_at")).toInstant();
            if (last.plus(Duration.ofMinutes(policy.timeoutMinutes())).isAfter(now)) {
                continue;
            }
            Run run = activeRuns("id = ?", row.get("id")).stream().findFirst().orElse(null);
            if (run == null) {
                continue;
            }
            event(run, "TIMEOUT", run.currentKey(), Map.of("minutes", policy.timeoutMinutes()));
            end(run, "TIMED_OUT", "timeout", now);
            routeLead(run.dealId(), now);
            ended++;
        }
        return ended;
    }

    /** A rep wrote in the conversation: the flow stops, so the customer is not asked anything more by the flow */
    public void takeOver(UUID conversationId, Instant now) {
        takeOver(conversationId, now, "rep_replied");
    }

    /**
     * A person answered the customer on the phone app (a coexistence number): the flow stops, reason phone_app (plan 29, §5).
     * A phone message names no rep, so a lead still without an owner is routed; otherwise nobody would have it.
     */
    public void takeOverFromPhone(UUID conversationId, Instant now) {
        for (Run run : takeOver(conversationId, now, "phone_app")) {
            Boolean queued = jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM lead_routing WHERE deal_id = ? AND queued_at IS NOT NULL)", Boolean.class, run.dealId());
            if (!Boolean.TRUE.equals(queued)) {
                routeLead(run.dealId(), now);
            }
        }
    }

    /** The runs it ended */
    private List<Run> takeOver(UUID conversationId, Instant now, String reason) {
        List<Run> runs = activeRuns("deal_id IN (SELECT id FROM deals WHERE conversation_id = ?)", conversationId);
        for (Run run : runs) {
            event(run, "TAKEN_OVER", run.currentKey(), Map.of());
            end(run, "TAKEN_OVER", reason, now);
        }
        return runs;
    }

    /**
     * Whether the new-lead flow this lead would start checks business hours itself (a condition on business.open), so
     * the inbound processor leaves the after-hours reply to it.
     */
    public boolean handlesAfterHours(UUID dealId) {
        return newLeadFlow(dealId).map(f -> Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM flow_node WHERE flow_id = ? AND node_type = 'condition' AND config->>'subject' = 'business.open')",
                Boolean.class, f.id()))).orElse(false);
    }

    /** Whether this contact is in a flow now */
    public boolean inFlow(UUID contactId) {
        return !activeRuns("contact_id = ?", contactId).isEmpty();
    }

    // ===== The AI step (plan 21, phase 5) =====

    /**
     * A question the agent may answer now: the run still stands at the step and nobody has answered. overtaken: the customer
     * wrote again, and that text has its own job. told: this run has already said that it is automated.
     */
    public record AgentTurn(UUID runId, String nodeKey, UUID messageId, String metaMessageId, UUID dealId, UUID contactId, UUID conversationId,
                            UUID owner, String instructions, int answers, int maxTurns, boolean told, boolean paused, boolean overtaken) {
    }

    /** A message at an ai_reply step. The model is not asked here: a job does it and comes back to agentReplied or agentHandedOff. */
    private boolean atAgentStep(Run run, Flow flow, Map<String, Node> nodes, Node node, String replyId, String text, Instant now) {
        if (replyId != null || OptOutService.isStop(text) || "[reaction message]".equals(text)) {
            // A second tap on the button that led here, a STOP or a thumbs-up: not a question, and no reason to stop answering
            event(run, "REPLY", node.key(), payload("replyId", replyId, "matched", "false"));
            return true;
        }
        if (text == null || OWN_WORDS.matcher(text).matches()) {
            // The agent can't see a photo or hear a voice note: a person must
            event(run, "REPLY", node.key(), payload("typed", false, "matched", "false"));
            leaveAgentStep(run, flow, nodes, node, "file", now);
            return true;
        }
        event(run, "REPLY", node.key(), Map.of("length", text.length()));
        jdbc.update("UPDATE flow_run SET last_advanced_at = ? WHERE id = ?", Timestamp.from(now), run.id()); // the timeout starts again
        askAgent(run, node.key());
        return true;
    }

    /** Whether the customer's first message still waits for its answer: the flow has sent and asked nothing for this lead */
    private boolean nothingSaidYet(Run run) {
        return Boolean.FALSE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM flow_run_event e JOIN flow_run r ON r.id = e.run_id "
                + "WHERE r.deal_id = ? AND (e.event_type IN ('SENT', 'REPLY') OR (e.event_type = 'STARTED' AND e.payload ->> 'trigger' IS NOT NULL)))",
                Boolean.class, run.dealId()));
    }

    /** Asks for an answer to the customer's latest message, when it is a text */
    private void askAgent(Run run, String nodeKey) {
        jdbc.query("SELECT * FROM (SELECT m.id, m.message_id, m.content_type, m.content_text FROM messages m JOIN deals d ON d.conversation_id = m.conversation_id "
                        + "WHERE d.id = ? AND m.sender_type = 'customer' ORDER BY m.created_at DESC LIMIT 1) l WHERE l.content_type = 'text'",
                rs -> {
                    String text = rs.getString("content_text");
                    if (text != null && !text.isBlank() && !OWN_WORDS.matcher(text).matches() && !OptOutService.isStop(text)) {
                        events.publishEvent(new AgentAsked(run.id(), nodeKey, rs.getObject("id", UUID.class), rs.getString("message_id")));
                    }
                }, run.dealId());
    }

    /** Empty when the run has left the step, a person or an earlier job has answered, or the lead is closed */
    public Optional<AgentTurn> agentTurn(AgentAsked asked) {
        return jdbc.query("SELECT r.deal_id, r.contact_id, r.vars ->> '" + AI_TURNS + "' AS answers, n.config::text AS config, c.id AS conversation_id, "
                        + "d.assigned_to, COALESCE(c.ai_paused AND c.ai_paused_reason = 'MANAGER', false) AS paused, " + ConversationAgent.OVERTAKEN + " AS overtaken, "
                        + "EXISTS (SELECT 1 FROM flow_run_event e WHERE e.run_id = r.id AND e.event_type = 'AI_REPLY') AS told "
                        + "FROM flow_run r JOIN flow_node n ON n.flow_id = r.flow_id AND n.node_key = r.current_node_key "
                        + "JOIN deals d ON d.id = r.deal_id JOIN conversations c ON c.id = d.conversation_id "
                        + "JOIN messages m ON m.id = ? AND m.conversation_id = c.id "
                        + "WHERE r.id = ? AND r.status = 'ACTIVE' AND r.current_node_key = ? AND n.node_type = 'ai_reply' AND d.status = 'open' "
                        + "AND c.ai_answered_message_id IS DISTINCT FROM m.id",
                (rs, i) -> {
                    JsonNode c = tree(rs.getString("config"));
                    String answers = rs.getString("answers");
                    return new AgentTurn(asked.runId(), asked.nodeKey(), asked.messageId(), asked.metaMessageId(), rs.getObject("deal_id", UUID.class),
                            rs.getObject("contact_id", UUID.class), rs.getObject("conversation_id", UUID.class), rs.getObject("assigned_to", UUID.class),
                            c.path("instructions").asText(""), answers == null ? 0 : Integer.parseInt(answers),
                            Math.max(1, Math.min(AI_TURNS_MAX, c.path("maxTurns").asInt(AI_TURNS_DEFAULT))),
                            rs.getBoolean("told"), rs.getBoolean("paused"), rs.getBoolean("overtaken"));
                }, asked.messageId(), asked.runId(), asked.nodeKey()).stream().findFirst();
    }

    /**
     * Sends the agent's answer and moves on when the customer is done or the step has answered enough. In a transaction that
     * holds the sender's lock, after agentTurn was read again. A failed send ends the run and routes the lead, as any step's does.
     */
    public void agentReplied(AgentTurn turn, String reply, boolean done, Instant now) {
        Run run = activeRuns("id = ?", turn.runId()).get(0);
        try {
            String metaId = messenger.sendText(run.contactId(), reply);
            messenger.recordAgentMessage(turn.conversationId(), reply, metaId, now);
        } catch (RuntimeException e) {
            log.warn("Flow step {} could not send the agent's answer ({})", turn.nodeKey(), e.getClass().getSimpleName());
            event(run, "ERROR", turn.nodeKey(), Map.of("error", "send_failed"));
            end(run, "FAILED", "send_failed", now);
            routeLead(run.dealId(), now);
            return;
        }
        conversations.answered(turn.conversationId(), turn.messageId());
        int answers = turn.answers() + 1;
        saveVar(run, AI_TURNS, String.valueOf(answers));
        event(run, "AI_REPLY", turn.nodeKey(), Map.of("answer", answers, "of", turn.maxTurns(), "done", done));
        jdbc.update("UPDATE flow_run SET last_advanced_at = ? WHERE id = ?", Timestamp.from(now), run.id());
        if (done || answers >= turn.maxTurns()) {
            Map<String, Node> nodes = nodes(run.flowId());
            advance(run, flow(run.flowId()), nodes, nodes.get(turn.nodeKey()).config().path("next").asText(null), now, true);
        }
    }

    /** The agent can't or may not answer: the flow goes on by handoff_next. In a transaction that holds the sender's lock. */
    public void agentHandedOff(AgentTurn turn, String reason, Instant now) {
        Run run = activeRuns("id = ?", turn.runId()).get(0);
        Map<String, Node> nodes = nodes(run.flowId());
        leaveAgentStep(run, flow(run.flowId()), nodes, nodes.get(turn.nodeKey()), reason, now);
    }

    private void leaveAgentStep(Run run, Flow flow, Map<String, Node> nodes, Node node, String reason, Instant now) {
        event(run, "AI_HANDOFF", node.key(), Map.of("reason", reason));
        advance(run, flow, nodes, node.config().path("handoff_next").asText(null), now, true);
    }

    /** Routes the lead now, whatever the flow does next. For an emergency. */
    public void routeNow(UUID dealId, Instant now) {
        routeLead(dealId, now);
    }

    // ===== Walking the steps =====

    /**
     * Runs steps from key until one waits for the customer or the run ends. A failed send ends the run; with
     * routeOnFailure it also routes the lead (the start leaves that to its caller).
     */
    Outcome advance(Run run, Flow flow, Map<String, Node> nodes, String key, Instant now, boolean routeOnFailure) {
        for (int step = 0; step < MAX_STEPS; step++) {
            Node node = key == null ? null : nodes.get(key);
            if (node == null) {
                event(run, "ERROR", key, Map.of("error", "missing_step"));
                end(run, "ROUTED", "missing_step", now);
                routeLead(run.dealId(), now);
                return Outcome.ROUTED;
            }
            JsonNode c = node.config();
            try {
                switch (node.type()) {
                    case "start" -> key = c.path("next").asText(null);
                    case "send_message" -> {
                        String body = fill(FlowLogic.text(c.path("text")), run, now);
                        String metaId = messenger.sendText(run.contactId(), body);
                        record(run, "text", body, metaId, now);
                        event(run, "SENT", node.key(), Map.of());
                        key = c.path("next").asText(null);
                    }
                    case "send_image" -> {
                        // Plan 24: the step's picture, with its caption (placeholders filled). A picture that is gone is a failed send.
                        String caption = fill(FlowLogic.text(c.path("caption")), run, now);
                        var picture = file(c, "image_id", FlowMedia.Kind.IMAGE).orElseThrow(() -> new IllegalStateException("image_missing"));
                        String metaId = messenger.sendImage(run.contactId(), picture, caption);
                        record(run, "image", caption.isBlank() ? null : caption, metaId, picture,
                                FlowLogic.uuidOrNull(c.path("image_id").asText("")), now);
                        event(run, "SENT", node.key(), Map.of());
                        key = c.path("next").asText(null);
                    }
                    case "send_document" -> {
                        // Plan 24: the step's PDF, under its file name, with its caption. A PDF that is gone is a failed send.
                        String caption = fill(FlowLogic.text(c.path("caption")), run, now);
                        var document = file(c, "document_id", FlowMedia.Kind.DOCUMENT)
                                .orElseThrow(() -> new IllegalStateException("document_missing"));
                        String metaId = messenger.sendDocument(run.contactId(), document, caption);
                        record(run, "document", caption.isBlank() ? document.fileName() : caption, metaId, document,
                                FlowLogic.uuidOrNull(c.path("document_id").asText("")), now);
                        event(run, "SENT", node.key(), Map.of());
                        key = c.path("next").asText(null);
                    }
                    case "send_link" -> {
                        // Plan 24: a button that opens the page, or the text with the link and Meta's preview
                        String body = fill(FlowLogic.text(c.path("text")), run, now);
                        String url = c.path("url").asText("");
                        boolean preview = "preview".equals(c.path("style").asText("button"));
                        String shown = preview ? FlowLogic.withUrl(body, url) : body;
                        String label = FlowLogic.truncate(FlowLogic.text(c.path("button_label")), BUTTON_TITLE_MAX);
                        String metaId = messenger.sendLink(run.contactId(), shown, label, url, preview);
                        record(run, preview ? "text" : "interactive", preview ? shown : shown + "\n" + url, metaId, now);
                        event(run, "SENT", node.key(), Map.of());
                        key = c.path("next").asText(null);
                    }
                    case "send_buttons" -> {
                        String body = fill(FlowLogic.text(c.path("text")), run, now);
                        List<Map<String, String>> buttons = options(node, run).stream()
                                .map(o -> button(o.replyId(), FlowLogic.truncate(o.title(), BUTTON_TITLE_MAX))).toList();
                        // Plan 24: an optional picture above the question. One that is gone is a failed send, like Send a picture.
                        var picture = c.hasNonNull("image_id")
                                ? file(c, "image_id", FlowMedia.Kind.IMAGE).orElseThrow(() -> new IllegalStateException("image_missing"))
                                : null;
                        String metaId = messenger.sendButtons(run.contactId(), body, buttons, picture);
                        if (picture != null) {
                            record(run, "interactive", body, metaId, picture, FlowLogic.uuidOrNull(c.path("image_id").asText("")), now);
                        } else {
                            record(run, "interactive", body, metaId, now);
                        }
                        return wait(run, node, now);
                    }
                    case "send_list" -> {
                        List<Option> rows = options(node, run);
                        String whenOne = c.path("when_one").asText("ask");
                        if (rows.isEmpty()) {
                            event(run, "SKIPPED", node.key(), Map.of("rows", 0));
                            key = c.hasNonNull("empty_next") ? c.path("empty_next").asText() : c.path("next").asText(null);
                            continue;
                        }
                        if (rows.size() == 1 && !"ask".equals(whenOne)) {
                            // One choice: "pick" takes it without asking (one doctor), "skip" moves on (one branch)
                            event(run, "SKIPPED", node.key(), Map.of("rows", 1, "when_one", whenOne));
                            if ("pick".equals(whenOne) && c.hasNonNull("save_to")) {
                                save(run, c.path("save_to").asText(), rows.get(0).value(), now);
                            }
                            key = rows.get(0).next();
                            continue;
                        }
                        String body = fill(FlowLogic.text(c.path("text")), run, now);
                        String label = FlowLogic.text(c.path("button_label"));
                        List<Map<String, String>> list = rows.stream()
                                .map(o -> button(o.replyId(), FlowLogic.truncate(o.title(), ROW_TITLE_MAX))).toList();
                        String metaId = messenger.sendList(run.contactId(), body, label.isBlank() ? "Choose" : label, list);
                        record(run, "interactive", body, metaId, now);
                        return wait(run, node, now);
                    }
                    case "collect_input" -> {
                        String body = fill(FlowLogic.text(c.path("text")), run, now);
                        String metaId = messenger.sendText(run.contactId(), body);
                        record(run, "text", body, metaId, now);
                        return wait(run, node, now);
                    }
                    case "ai_reply" -> {
                        saveVar(run, AI_TURNS, "0");
                        boolean first = nothingSaidYet(run);
                        Outcome waiting = wait(run, node, now);
                        if (first) {
                            askAgent(run, node.key());
                        }
                        return waiting;
                    }
                    case "ask_call_permission" -> {
                        String body = fill(FlowLogic.text(c.path("text")), run, now);
                        if (body == null || body.isBlank()) {
                            body = DEFAULT_CALL_TEXT;
                        }
                        if (windowOpen(run.dealId(), now)) {
                            String metaId;
                            try {
                                metaId = messenger.sendCallPermissionRequest(run.contactId(), body);
                            } catch (RuntimeException e) {
                                if (!callLimitReached(e)) {
                                    throw e;
                                }
                                // WhatsApp won't ask this customer again yet (it has asked too often): a rep calls back instead
                                event(run, "ERROR", node.key(), Map.of("error", CALL_LIMIT));
                                callbackTask(run, now);
                                end(run, "ROUTED", CALL_LIMIT, now);
                                return Outcome.ROUTED;
                            }
                            record(run, "interactive", body, metaId, now);
                        } else {
                            // Outside the window only an approved call-permission template may go (the rep's Ask to call does the same)
                            TemplateService.Template t = callPermissionTemplate(run).orElse(null);
                            if (t == null) {
                                event(run, "ERROR", node.key(), Map.of("error", "no_call_permission_template"));
                                end(run, "ROUTED", "no_call_permission_template", now);
                                routeLead(run.dealId(), now);
                                return Outcome.ROUTED;
                            }
                            String metaId = messenger.sendTemplate(run.contactId(), t.name(), t.language(), List.of());
                            record(run, "template", t.body(), metaId, t.name(), now);
                        }
                        event(run, "SENT", node.key(), Map.of());
                        key = c.path("next").asText(null);
                    }
                    case "wait_call_permission" -> {
                        return wait(run, node, now);
                    }
                    case "send_template" -> {
                        String problem = sendTemplate(run, c, now);
                        if (problem != null) {
                            event(run, "ERROR", node.key(), Map.of("error", problem));
                            end(run, "ROUTED", problem, now);
                            routeLead(run.dealId(), now);
                            return Outcome.ROUTED;
                        }
                        event(run, "SENT", node.key(), Map.of("template", c.path("template").asText("")));
                        key = c.path("next").asText(null);
                    }
                    case "condition" -> {
                        boolean yes = FlowLogic.compare(c.path("operator").asText("equals"),
                                subject(run, c.path("subject").asText(""), now), c.path("value").asText(null));
                        key = yes ? c.path("true_next").asText(null) : c.path("false_next").asText(null);
                    }
                    case "set_field" -> {
                        save(run, c.path("field").asText(""), c.hasNonNull("value") ? c.path("value").asText() : null, now);
                        key = c.path("next").asText(null);
                    }
                    case "book_appointment" -> {
                        String failed = book(run, now);
                        if (failed == null) {
                            key = c.path("next").asText(null);
                        } else if (c.hasNonNull("fail_next") && ("SLOT_TAKEN".equals(failed) || "not_a_slot".equals(failed))) {
                            key = c.path("fail_next").asText();
                        } else {
                            // Anything else (no doctor, already booked): a rep takes it from here
                            end(run, "ROUTED", "booking_failed", now);
                            routeLead(run.dealId(), now);
                            return Outcome.ROUTED;
                        }
                    }
                    case "start_flow" -> {
                        return handOver(run, c.path("flow").asText(null), node.key(), now, routeOnFailure);
                    }
                    case "route" -> {
                        event(run, "ROUTED", node.key(), Map.of());
                        end(run, "ROUTED", "route", now);
                        routeLead(run.dealId(), now);
                        return Outcome.ROUTED;
                    }
                    case "end" -> {
                        event(run, "COMPLETED", node.key(), Map.of());
                        end(run, "COMPLETED", "end", now);
                        return Outcome.COMPLETED;
                    }
                    default -> {
                        event(run, "ERROR", node.key(), Map.of("error", "unknown_step_type", "type", node.type()));
                        end(run, "ROUTED", "unknown_step_type", now);
                        routeLead(run.dealId(), now);
                        return Outcome.ROUTED;
                    }
                }
            } catch (RuntimeException e) {
                log.warn("Flow step {} failed, ending the run: {}", node.key(), e.getMessage());
                event(run, "ERROR", node.key(), Map.of("error", String.valueOf(e.getMessage())));
                end(run, "FAILED", "send_failed", now);
                if (routeOnFailure) {
                    routeLead(run.dealId(), now);
                }
                return Outcome.FAILED;
            }
        }
        event(run, "ERROR", key, Map.of("error", "too_many_steps"));
        end(run, "ROUTED", "too_many_steps", now);
        routeLead(run.dealId(), now);
        return Outcome.ROUTED;
    }

    /** A step's file (plan 24) named by its config's idField, when it exists and is of this kind */
    private Optional<com.kvs.crm.channel.service.MediaUploads.Media> file(JsonNode c, String idField, FlowMedia.Kind kind) {
        UUID id = FlowLogic.uuidOrNull(c.path(idField).asText(""));
        return id == null ? Optional.empty() : media.media(id, kind);
    }

    private Outcome wait(Run run, Node node, Instant now) {
        jdbc.update("UPDATE flow_run SET current_node_key = ?, last_advanced_at = ? WHERE id = ?", node.key(), Timestamp.from(now), run.id());
        event(run, "SENT", node.key(), Map.of());
        return Outcome.WAITING;
    }

    /** The options of a button or list step: its static buttons or rows, or rows from the tenant's data */
    List<Option> options(Node node, Run run) {
        JsonNode c = node.config();
        String next = c.path("next").asText(null);
        String source = c.path("source").asText("static");
        if ("send_buttons".equals(node.type())) {
            return staticOptions(c.path("buttons"), run, next);
        }
        return switch (source) {
            case "products" -> jdbc.query("SELECT code, label FROM skill WHERE type = 'PRODUCT' ORDER BY code LIMIT ?",
                    (rs, i) -> new Option("prod:" + rs.getString("code"), rs.getString("label"), rs.getString("code"), next), MAX_LIST_ROWS);
            case "doctors" -> jdbc.query("SELECT d.id, d.name FROM doctor d JOIN deals x ON x.id = ? "
                            + "WHERE d.active AND " + DOCTOR_FOR_LEAD + " AND d.branch_id = x.branch_id ORDER BY d.name LIMIT ?",
                    (rs, i) -> new Option("doc:" + rs.getString("id"), rs.getString("name"), rs.getString("id"), next),
                    run.dealId(), MAX_LIST_ROWS);
            case "days" -> dayOptions(run, next);
            case "slots" -> slotOptions(run, next);
            case "branches" -> leadBranch.activeBranches().stream().limit(MAX_LIST_ROWS)
                    .map(b -> new Option("branch:" + b.get("id"), String.valueOf(b.get("name")), String.valueOf(b.get("id")), next))
                    .toList();
            default -> staticOptions(c.path("rows"), run, next);
        };
    }

    private List<Option> staticOptions(JsonNode items, Run run, String defaultNext) {
        List<Option> out = new ArrayList<>();
        for (JsonNode b : items) {
            out.add(new Option(b.path("reply_id").asText(), FlowLogic.text(b.path("title")),
                    b.hasNonNull("value") ? b.path("value").asText() : null,
                    b.hasNonNull("next") ? b.path("next").asText() : defaultNext));
        }
        return out;
    }

    /**
     * Whether a reply picks this option. A data list also accepts any reply with its prefix (prod:, doc:, branch:), as
     * the bot did: the value is checked where it is saved (a doctor must be of the product; a branch must exist).
     */
    private static boolean optionMatches(Node node, Option option, String replyId) {
        if (option.replyId().equals(replyId)) {
            return true;
        }
        String prefix = prefixOf(node.config().path("source").asText("static"));
        return prefix != null && replyId.startsWith(prefix);
    }

    private static String valueOf(Node node, Option option, String replyId) {
        String prefix = prefixOf(node.config().path("source").asText("static"));
        if (prefix != null && replyId.startsWith(prefix)) {
            return replyId.substring(prefix.length());
        }
        return option.value();
    }

    private static String prefixOf(String source) {
        return switch (source) {
            case "products" -> "prod:";
            case "doctors" -> "doc:";
            case "branches" -> "branch:";
            case "days" -> "day:";
            case "slots" -> "slot:";
            default -> null;
        };
    }

    /**
     * The typed text a collect_input step accepts, trimmed, or null: a tap, a message that is not text, an empty text, one
     * shorter than min_length or longer than the field keeps. Nothing is clipped: too long is asked again.
     */
    static String typedAnswer(JsonNode config, String replyId, String text) {
        if (replyId != null || text == null) {
            return null;
        }
        String answer = text.trim();
        String field = config.path("save_to").asText("");
        int max = field.startsWith("vars.") ? INPUT_VAR_MAX : INPUT_MAX.getOrDefault(field, 0);
        int min = Math.max(1, config.path("min_length").asInt(1));
        int length = answer.codePointCount(0, answer.length());
        return length >= min && length <= max ? answer : null;
    }

    /** Saves an answer on the contact or the lead: contact.language, lead.product, lead.quantity, lead.doctor, lead.branch */
    private void save(Run run, String field, String value, Instant now) {
        save(run, field, value, now, false);
    }

    /**
     * Saves an answer. A typed answer (collect_input: lead.size, lead.address or a run variable) is logged by its length
     * only, so the run's events never hold the customer's text.
     */
    private void save(Run run, String field, String value, Instant now, boolean typed) {
        Timestamp at = Timestamp.from(now);
        Map<String, Object> logged = typed ? Map.of("field", field, "length", value == null ? 0 : value.length())
                : payload("field", field, "value", value);
        if (field.startsWith("vars.")) {
            // A value the flow keeps for later steps (the chosen day and time)
            saveVar(run, field.substring("vars.".length()), value);
            event(run, "SAVED", null, logged);
            return;
        }
        switch (field) {
            case "contact.language" -> jdbc.update("UPDATE contacts SET language = ?, updated_at = ? WHERE id = ?",
                    "other".equals(value) ? null : value, at, run.contactId());
            case "lead.product" -> jdbc.update("UPDATE deals SET product = ?, updated_at = ? WHERE id = ?", value, at, run.dealId());
            // Typed by the customer (collect_input), already checked against INPUT_MAX
            case "lead.size" -> jdbc.update("UPDATE deals SET size = ?, updated_at = ? WHERE id = ?", value, at, run.dealId());
            case "lead.address" -> jdbc.update("UPDATE deals SET delivery_address = ?, updated_at = ? WHERE id = ?", value, at, run.dealId());
            // 1 to 9999 (ck_deals_quantity): anything else is left out, since a violation would abort the whole message
            case "lead.quantity" -> {
                Integer quantity = quantityOf(value);
                if (quantity != null) {
                    jdbc.update("UPDATE deals SET quantity = ?, updated_at = ? WHERE id = ?", quantity, at, run.dealId());
                }
            }
            // Only an active doctor of the lead's product at the lead's branch is accepted; anything else leaves the lead without one
            case "lead.doctor" -> jdbc.update("UPDATE deals SET doctor_id = (SELECT d.id FROM doctor d JOIN deals x ON x.id = ? "
                    + "WHERE d.id = CAST(? AS uuid) AND d.active AND " + DOCTOR_FOR_LEAD + " AND d.branch_id = x.branch_id), "
                    + "updated_at = ? WHERE id = ?",
                    run.dealId(), uuidOrNull(value), at, run.dealId());
            case "lead.branch" -> {
                UUID branch = uuidOrNull(value) == null ? null : UUID.fromString(value);
                try {
                    if (branch != null) {
                        leadBranch.move(run.dealId(), branch, now);
                    }
                } catch (IllegalArgumentException e) {
                    log.warn("Flow got a branch reply it could not use: {}", value);
                }
            }
            default -> log.warn("Flow tried to save an unknown field {}", field);
        }
        event(run, "SAVED", null, logged);
    }

    private static Integer quantityOf(String value) {
        try {
            int q = Integer.parseInt(value == null ? "" : value.trim());
            return q >= 1 && q <= 9999 ? q : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** A value a condition step compares */
    private String subject(Run run, String subject, Instant now) {
        return switch (subject) {
            case "business.open" -> String.valueOf(hours.isOpen(now));
            case "contact.language" -> contactLanguage(run.contactId());
            case "lead.product" -> one("SELECT product FROM deals WHERE id = ?", run.dealId());
            case "lead.doctor" -> one("SELECT doctor_id::text FROM deals WHERE id = ?", run.dealId());
            case "count.doctors" -> one("SELECT count(*)::text FROM doctor d JOIN deals x ON x.id = ? "
                            + "WHERE d.active AND " + DOCTOR_OF_PRODUCT + " AND d.branch_id = x.branch_id",
                    run.dealId());
            case "count.branches" -> String.valueOf(leadBranch.activeBranches().size());
            default -> null;
        };
    }

    // ===== Calls and templates =====

    /** Whether a send failed because WhatsApp's limit on call-permission requests to this customer is reached (#138009) */
    static boolean callLimitReached(RuntimeException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains("(#" + META_CALL_LIMIT + ")")) {
                return true;
            }
        }
        return false;
    }

    /** The approved call-permission template in the contact's language (Hindi when the contact is Hindi), else in English */
    private Optional<TemplateService.Template> callPermissionTemplate(Run run) {
        String waba = messenger.wabaOf(run.contactId());
        if (waba == null) {
            return Optional.empty();
        }
        String language = "hi".equals(contactLanguage(run.contactId())) ? "hi" : "en";
        return templates.approvedCallPermission(waba, language).or(() -> templates.approvedCallPermission(waba, "en"));
    }

    /**
     * Sends the step's approved template (config template = its name, language = en or hi, en by default), its variables
     * filled from the lead. Returns null when sent, otherwise why not: no_template (not approved on this number's account)
     * or no_appointment (the template names an appointment the lead does not have).
     */
    private String sendTemplate(Run run, JsonNode c, Instant now) {
        String name = c.path("template").asText("").trim();
        String language = c.path("language").asText("en");
        String waba = messenger.wabaOf(run.contactId());
        TemplateService.Template t = name.isEmpty() || waba == null ? null
                : templates.approvedNamed(waba, name, language).filter(TemplateService.Template::complete).orElse(null);
        if (t == null) {
            return "no_template";
        }
        Map<String, String> sources = templateSources(run, now);
        if (templates.needsAppointment(t, sources)) {
            return "no_appointment";
        }
        TemplateService.Filled filled = templates.fill(t, sources);
        String metaId = messenger.sendTemplate(run.contactId(), t.name(), t.language(), filled.params());
        record(run, "template", filled.preview(), metaId, t.name(), now);
        return null;
    }

    /** The lead's values for a template's variables, as a rep's template send fills them (there is no rep: REP_FIRST_NAME falls back) */
    private Map<String, String> templateSources(Run run, Instant now) {
        Map<String, String> out = new HashMap<>();
        String name = one("SELECT name FROM contacts WHERE id = ?", run.contactId());
        out.put("CUSTOMER_FIRST_NAME", name == null || name.isBlank() ? null : name.trim().split("\\s+")[0]);
        out.put("PRODUCT", one("SELECT COALESCE(s.label, d.product) FROM deals d LEFT JOIN skill s ON s.code = d.product AND s.type = 'PRODUCT' "
                + "WHERE d.id = ?", run.dealId()));
        out.put("DOCTOR", one("SELECT doc.name FROM deals d JOIN doctor doc ON doc.id = d.doctor_id WHERE d.id = ?", run.dealId()));
        out.put("BUSINESS_NAME", one("SELECT display_name FROM common.tenant_schemas WHERE tenant_id = ?", tenant()));
        List<java.util.UUID> branch = jdbc.queryForList("SELECT branch_id FROM deals WHERE id = ?", java.util.UUID.class, run.dealId());
        out.putAll(BranchService.templateValues(jdbc, branch.isEmpty() ? null : branch.get(0)));
        out.putAll(TemplateVariableService.sendValues(jdbc));
        List<Map<String, Object>> next = jdbc.queryForList("SELECT id, start_at FROM appointment WHERE deal_id = ? "
                + "AND status IN ('BOOKED','CONFIRMED') AND start_at >= ? ORDER BY start_at LIMIT 1", run.dealId(), Timestamp.from(now));
        if (!next.isEmpty()) {
            out.put("APPOINTMENT_DATETIME", TemplateService.appointmentDateTime(((Timestamp) next.get(0).get("start_at")).toInstant()));
            out.put("APPOINTMENT_REF", TemplateService.appointmentRef((UUID) next.get(0).get("id")));
        }
        return out;
    }

    /**
     * The customer allowed calls (or WhatsApp won't ask again yet): the lead gets an owner (routed now if it has none, so
     * someone can call) and a CALLBACK task due now, unless one is already open for this lead. The task is made even when no
     * rep is free yet, as for a missed call.
     */
    private void callbackTask(Run run, Instant now) {
        routeLead(run.dealId(), now);
        List<UUID> owners = jdbc.query("SELECT assigned_to FROM deals WHERE id = ?", (rs, i) -> rs.getObject("assigned_to", UUID.class), run.dealId());
        // No owner yet (after hours, everyone busy): the task is made anyway, as for a missed call, and waits for the lead's rep
        UUID owner = owners.isEmpty() ? null : owners.get(0);
        int made = jdbc.update("INSERT INTO task (tenant_id, deal_id, owner_id, type, due_at, created_at) SELECT ?, ?, ?, 'CALLBACK', ?, ? "
                        + "WHERE NOT EXISTS (SELECT 1 FROM task WHERE deal_id = ? AND type = 'CALLBACK' AND done_at IS NULL)",
                tenant(), run.dealId(), owner, Timestamp.from(now), Timestamp.from(now), run.dealId());
        if (made > 0) {
            event(run, "TASK", null, Map.of("type", "CALLBACK"));
        }
    }

    // ===== Hand-over to another flow =====

    /**
     * Ends this run and starts the target flow's run for the same lead. The target must be ACTIVE, another flow, and this run
     * must not itself come from a hand-over. Otherwise the lead goes to a rep, never left without an owner.
     */
    private Outcome handOver(Run run, String target, String stepKey, Instant now, boolean routeOnFailure) {
        String id = uuidOrNull(target);
        String problem = null;
        Flow next = null;
        if (id == null) {
            problem = "no_flow";
        } else if (id.equals(run.flowId().toString())) {
            problem = "same_flow";
        } else if (hops(run) >= MAX_HAND_OVERS) {
            problem = "too_many_hand_overs";
        } else {
            next = jdbc.query("SELECT id, version, entry_node_key, fallback_policy::text AS policy FROM flow WHERE id = CAST(? AS uuid) AND status = 'ACTIVE'",
                    (rs, i) -> new Flow(rs.getObject("id", UUID.class), rs.getInt("version"), rs.getString("entry_node_key"),
                            Policy.of(tree(rs.getString("policy")))), id).stream().findFirst().orElse(null);
            if (next == null || next.entryKey() == null) {
                problem = "flow_unavailable";
            }
        }
        if (problem != null) {
            event(run, "ERROR", stepKey, Map.of("error", problem));
            end(run, "ROUTED", problem, now);
            routeLead(run.dealId(), now);
            return Outcome.ROUTED;
        }
        event(run, "HANDED_OVER", stepKey, Map.of("toFlow", id));
        end(run, "COMPLETED", "handed_over", now);
        UUID runId = jdbc.queryForObject("INSERT INTO flow_run (tenant_id, flow_id, flow_version, contact_id, deal_id, current_node_key, vars, "
                        + "started_at, last_advanced_at) VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?) RETURNING id", UUID.class,
                tenant(), next.id(), next.version(), run.contactId(), run.dealId(), next.entryKey(),
                write(Map.of("handed_from", run.flowId().toString(), "hops", String.valueOf(hops(run) + 1))), Timestamp.from(now), Timestamp.from(now));
        jdbc.update("UPDATE flow SET run_count = run_count + 1, last_run_at = ? WHERE id = ?", Timestamp.from(now), next.id());
        Run started = new Run(runId, next.id(), run.contactId(), run.dealId(), next.entryKey(), 0);
        event(started, "STARTED", next.entryKey(), Map.of("flowVersion", next.version(), "handedFrom", run.flowId().toString()));
        return advance(started, next, nodes(next.id()), next.entryKey(), now, routeOnFailure);
    }

    // ===== Booking =====

    /** The doctor the lead has chosen (or was given), or null */
    private UUID leadDoctor(Run run) {
        List<UUID> rows = jdbc.query("SELECT doctor_id FROM deals WHERE id = ?", (rs, i) -> rs.getObject("doctor_id", UUID.class), run.dealId());
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** The next days with free times for the lead's doctor, up to 10 rows: "Wed 9 Dec · 4 free". No doctor: no rows. */
    private List<Option> dayOptions(Run run, String next) {
        UUID doctor = leadDoctor(run);
        if (doctor == null) {
            return List.of();
        }
        LocalDate today = LocalDate.now(clock.withZone(BusinessHours.ZONE));
        return slotService.free(doctor, today, today.plusDays(DAYS_AHEAD)).countByDay().entrySet().stream()
                .filter(e -> e.getValue() > 0).limit(MAX_LIST_ROWS)
                .map(e -> new Option("day:" + e.getKey(), DAY_TITLE.format(e.getKey()) + " · " + e.getValue() + " free",
                        e.getKey().toString(), next))
                .toList();
    }

    /**
     * The free times of the chosen day (vars.day), 9 to a page and a "More times" row when more follow. The row for a time
     * is slot:<epoch seconds>, and that is the value kept.
     */
    private List<Option> slotOptions(Run run, String next) {
        UUID doctor = leadDoctor(run);
        String day = var(run, "day");
        if (doctor == null || day == null) {
            return List.of();
        }
        LocalDate date;
        try {
            date = LocalDate.parse(day);
        } catch (RuntimeException e) {
            return List.of();
        }
        List<SlotMath.Slot> free = slotService.free(doctor, date, date).slots();
        int from = Math.min(page(run) * SLOTS_PER_PAGE, free.size());
        List<Option> out = new ArrayList<>();
        for (SlotMath.Slot slot : free.subList(from, Math.min(from + SLOTS_PER_PAGE, free.size()))) {
            long at = slot.startAt().getEpochSecond();
            out.add(new Option("slot:" + at, TIME_TITLE.format(slot.startAt().atZone(BusinessHours.ZONE)), String.valueOf(at), next));
        }
        if (from + SLOTS_PER_PAGE < free.size()) {
            out.add(new Option(MORE_TIMES, "More times", null, null));
        }
        return out;
    }

    /**
     * Books the time kept in vars.slot. Returns null when it is booked, otherwise the reason code (SLOT_TAKEN and
     * not_a_slot mean "ask for another time"). The booking is real: an appointment for the lead's doctor, shown in
     * Appointments and on the lead.
     */
    private String book(Run run, Instant now) {
        String slot = var(run, "slot");
        try {
            Instant start = Instant.ofEpochSecond(Long.parseLong(slot));
            UUID id = appointments.bookForCustomer(run.dealId(), start);
            event(run, "BOOKED", null, payload("appointmentId", id.toString(), "startAt", start.toString()));
            return null;
        } catch (ApiException e) {
            event(run, "BOOKING_FAILED", null, payload("code", e.code(), "message", e.getMessage()));
            return e.code();
        } catch (NumberFormatException e) {
            event(run, "BOOKING_FAILED", null, payload("code", "no_slot", "message", "No time was chosen"));
            return "no_slot";
        }
    }

    /** A value kept for later steps in this run */
    private String var(Run run, String key) {
        List<String> rows = jdbc.queryForList("SELECT vars ->> ? FROM flow_run WHERE id = ?", String.class, key, run.id());
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** How many hand-overs led to this run */
    private int hops(Run run) {
        try {
            String h = var(run, "hops");
            return h == null ? 0 : Integer.parseInt(h);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private int page(Run run) {
        try {
            String p = var(run, "page");
            return p == null ? 0 : Math.max(0, Integer.parseInt(p));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Keeps a value for later steps. Choosing another day starts its times at the first page. */
    private void saveVar(Run run, String key, String value) {
        if (!key.matches("[a-z0-9_]{1,30}")) {
            log.warn("Flow tried to keep a value under a bad name {}", key);
            return;
        }
        jdbc.update("UPDATE flow_run SET vars = jsonb_set(vars, ARRAY[?], to_jsonb(CAST(? AS text)), true) WHERE id = ?", key, value, run.id());
        if ("day".equals(key)) {
            jdbc.update("UPDATE flow_run SET vars = vars - 'page' WHERE id = ?", run.id());
        }
    }

    /**
     * Fills {{contact.firstName}}, {{lead.product}}, {{business.hours}} (the tenant's hours in words) and
     * {{business.opening}} (the next opening after now), {{appointment.datetime}} and {{appointment.doctor}} (the lead's booked time) in a text
     */
    private String fill(String text, Run run, Instant now) {
        if (text == null || !text.contains("{{")) {
            return text;
        }
        String out = text;
        if (out.contains("{{contact.firstName}}")) {
            String name = one("SELECT name FROM contacts WHERE id = ?", run.contactId());
            String first = name == null || name.isBlank() ? "" : name.trim().split("\\s+")[0];
            out = out.replace("{{contact.firstName}}", first);
        }
        if (out.contains("{{lead.quantity}}")) {
            String quantity = one("SELECT quantity::text FROM deals WHERE id = ?", run.dealId());
            out = out.replace("{{lead.quantity}}", quantity == null ? "" : quantity);
        }
        if (out.contains("{{lead.size}}")) {
            String size = one("SELECT size FROM deals WHERE id = ?", run.dealId());
            out = out.replace("{{lead.size}}", size == null ? "" : size);
        }
        if (out.contains("{{lead.address}}")) {
            String address = one("SELECT delivery_address FROM deals WHERE id = ?", run.dealId());
            out = out.replace("{{lead.address}}", address == null ? "" : address);
        }
        if (out.contains("{{lead.product}}")) {
            String product = one("SELECT COALESCE(s.label, d.product) FROM deals d LEFT JOIN skill s ON s.code = d.product AND s.type = 'PRODUCT' "
                    + "WHERE d.id = ?", run.dealId());
            out = out.replace("{{lead.product}}", product == null ? "" : product);
        }
        if (out.contains("{{appointment.")) {
            List<Map<String, Object>> booked = jdbc.queryForList("SELECT a.start_at, d.name FROM appointment a JOIN doctor d ON d.id = a.doctor_id "
                    + "WHERE a.deal_id = ? AND a.status IN ('BOOKED','CONFIRMED') ORDER BY a.created_at DESC LIMIT 1", run.dealId());
            String when = booked.isEmpty() ? "" : TemplateService.appointmentDateTime(((Timestamp) booked.get(0).get("start_at")).toInstant());
            String doctor = booked.isEmpty() ? "" : String.valueOf(booked.get(0).get("name"));
            out = out.replace("{{appointment.datetime}}", when).replace("{{appointment.doctor}}", doctor);
        }
        if (out.contains("{{business.")) {
            BusinessHours.Week week = hours.week();
            out = out.replace("{{business.hours}}", week.describe()).replace("{{business.opening}}", week.describeOpening(now));
        }
        return out;
    }

    // ===== Storage =====

    private Optional<Flow> newLeadFlow(UUID dealId) {
        return jdbc.query("SELECT id, version, entry_node_key, fallback_policy::text AS policy FROM flow "
                        + "WHERE status = 'ACTIVE' AND trigger_type = 'NEW_LEAD' "
                        + "AND (branch_id IS NULL OR branch_id = (SELECT branch_id FROM deals WHERE id = ?)) "
                        + "ORDER BY branch_id NULLS LAST LIMIT 1",
                (rs, i) -> new Flow(rs.getObject("id", UUID.class), rs.getInt("version"), rs.getString("entry_node_key"),
                        Policy.of(tree(rs.getString("policy")))), dealId).stream().findFirst();
    }

    private Flow flow(UUID id) {
        return jdbc.queryForObject("SELECT id, version, entry_node_key, fallback_policy::text AS policy FROM flow WHERE id = ?",
                (rs, i) -> new Flow(rs.getObject("id", UUID.class), rs.getInt("version"), rs.getString("entry_node_key"),
                        Policy.of(tree(rs.getString("policy")))), id);
    }

    Map<String, Node> nodes(UUID flowId) {
        Map<String, Node> out = new LinkedHashMap<>();
        jdbc.query("SELECT node_key, node_type, config::text AS config FROM flow_node WHERE flow_id = ?", rs -> {
            out.put(rs.getString("node_key"), new Node(rs.getString("node_key"), rs.getString("node_type"), tree(rs.getString("config"))));
        }, flowId);
        return out;
    }

    private List<Run> activeRuns(String where, Object arg) {
        return jdbc.query("SELECT id, flow_id, contact_id, deal_id, current_node_key, reprompt_count FROM flow_run WHERE status = 'ACTIVE' AND " + where,
                (rs, i) -> new Run(rs.getObject("id", UUID.class), rs.getObject("flow_id", UUID.class), rs.getObject("contact_id", UUID.class),
                        rs.getObject("deal_id", UUID.class), rs.getString("current_node_key"), rs.getInt("reprompt_count")), arg);
    }

    private void end(Run run, String status, String reason, Instant now) {
        jdbc.update("UPDATE flow_run SET status = ?, end_reason = ?, ended_at = ? WHERE id = ? AND status = 'ACTIVE'",
                status, reason, Timestamp.from(now), run.id());
    }

    /** Routes the lead, unless it was closed or already has an owner (as the bot's finish) */
    private void routeLead(UUID dealId, Instant now) {
        if (dealId == null) {
            return;
        }
        Boolean unowned = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM deals WHERE id = ? AND status = 'open' AND assigned_to IS NULL)", Boolean.class, dealId);
        if (Boolean.TRUE.equals(unowned)) {
            routing.route(dealId, Set.of(), "NEW", now);
        }
    }

    /** Stores what the flow sent in the lead's conversation, read now because a branch move can change it */
    private void record(Run run, String type, String body, String metaId, Instant now) {
        record(run, type, body, metaId, null, now);
    }

    /** Stores a sent message with the flow file it carried (plan 24), so the conversation view can show it */
    private void record(Run run, String type, String body, String metaId, com.kvs.crm.channel.service.MediaUploads.Media file,
                        UUID fileId, Instant now) {
        UUID conversation = jdbc.queryForObject("SELECT conversation_id FROM deals WHERE id = ?", UUID.class, run.dealId());
        if (conversation != null) {
            messenger.recordBotMessage(conversation, type, body, metaId, null, FlowMedia.URL_PREFIX + fileId, file.contentType(), now);
        }
    }

    /** Stores a sent message in the lead's conversation; templateName is the approved template it was, or null */
    private void record(Run run, String type, String body, String metaId, String templateName, Instant now) {
        UUID conversation = jdbc.queryForObject("SELECT conversation_id FROM deals WHERE id = ?", UUID.class, run.dealId());
        if (conversation != null) {
            messenger.recordBotMessage(conversation, type, body, metaId, templateName, now);
        }
    }

    private void event(Run run, String type, String nodeKey, Map<String, ?> payload) {
        jdbc.update("INSERT INTO flow_run_event (run_id, event_type, node_key, payload) VALUES (?, ?, ?, CAST(? AS jsonb))",
                run.id(), type, nodeKey, write(payload));
    }

    private String contactLanguage(UUID contactId) {
        return one("SELECT language FROM contacts WHERE id = ?", contactId);
    }

    private String one(String sql, Object arg) {
        List<String> rows = jdbc.queryForList(sql, String.class, arg);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private JsonNode tree(String text) {
        try {
            return text == null ? json.createObjectNode() : json.readTree(text);
        } catch (Exception e) {
            return json.createObjectNode();
        }
    }

    private String write(Map<String, ?> payload) {
        try {
            return json.writeValueAsString(payload);
        } catch (Exception e) {
            return "{}";
        }
    }

    /** A map that allows null values (Map.of does not) */
    private static Map<String, Object> payload(String k1, Object v1, String k2, Object v2) {
        Map<String, Object> m = new HashMap<>();
        m.put(k1, v1);
        m.put(k2, v2);
        return m;
    }

    private static String uuidOrNull(String s) {
        if (s == null) {
            return null;
        }
        try {
            return UUID.fromString(s).toString();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Map<String, String> button(String id, String title) {
        return Map.of("id", id, "title", title);
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
