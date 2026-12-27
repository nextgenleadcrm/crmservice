package com.kvs.crm.automation.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.business.BusinessSettings;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.ai.config.AiConfigService;
import com.kvs.crm.automation.service.FlowValidator.Issue;
import com.kvs.crm.automation.service.FlowValidator.Node;
import com.kvs.crm.web.ApiException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The flows the tenant builds (plan 16, "API"): listing, drafts from a starter, saving with the validator, activating,
 * deactivating, duplicating, deleting or archiving, and the runs. Admins write; managers read.
 *
 * Editing: a flow can be saved only while it is a draft. An active flow is deactivated first, so the customer never
 * meets a half-saved flow (the plan's draft copy of an active flow is not built yet).
 */
@Service
public class FlowService {

    static final int NAME_MAX = 80;
    static final int RUNS_PAGE_MAX = 100;
    static final int RUNS_PAGE_DEFAULT = 50;
    static final Set<String> TRIGGERS = Set.of("NEW_LEAD", "KEYWORD", "MANUAL", "TEMPLATE_REPLY");
    /**
     * The triggers that can be turned on today: a new lead, MANUAL (a flow another flow hands over to, by its start_flow
     * step, or a rep starts from a lead) and TEMPLATE_REPLY (a tap on a template's quick-reply button). Keywords come later.
     */
    static final Set<String> ACTIVATABLE_TRIGGERS = Set.of("NEW_LEAD", "MANUAL", "TEMPLATE_REPLY");
    static final Set<String> STARTERS = Set.of("blank", "lead_intake", "booking", "call_permission");
    /** A call-permission answer can take a while: ask again once, and wait 10 minutes */
    static final String CALL_POLICY = "{\"onUnknownReply\":\"REPROMPT\",\"maxReprompts\":1,\"timeoutMinutes\":10,\"onExhaust\":\"ROUTE\"}";
    static final Set<String> RUN_STATUSES = Set.of("ACTIVE", "COMPLETED", "ROUTED", "TIMED_OUT", "TAKEN_OVER", "FAILED");
    static final Pattern KEY = Pattern.compile("^[a-z0-9_]{1,40}$");
    /** Same as the Lead intake flow: a reply that matches nothing routes the lead at once, silence for 2 minutes too */
    static final String ROUTE_POLICY = "{\"onUnknownReply\":\"ROUTE\",\"maxReprompts\":0,\"timeoutMinutes\":2,\"onExhaust\":\"ROUTE\"}";
    static final String DEFAULT_POLICY = "{\"onUnknownReply\":\"REPROMPT\",\"maxReprompts\":2,\"timeoutMinutes\":2,\"onExhaust\":\"ROUTE\"}";
    static final UUID NO_FLOW = new UUID(0, 0);

    /** A step as the admin's editor sends it. x and y are the canvas position. */
    public record NodeBody(String key, String type, JsonNode config, Integer x, Integer y) {
    }

    /** The whole flow as the editor saves it */
    public record FlowBody(String name, String description, String triggerType, JsonNode triggerConfig, UUID branchId,
                           String entryNodeKey, List<NodeBody> nodes) {
    }

    /** A new flow: a starter ("blank" or "lead_intake"), or nothing for a blank one */
    public record CreateBody(String name, String starter, String triggerType, UUID branchId) {
    }

    public record FlowSummary(UUID id, String name, String description, String status, String triggerType, UUID branchId,
                              int version, int runCount, Instant lastRunAt, Instant updatedAt, int runsLast30Days) {
    }

    public record NodeView(String key, String type, JsonNode config, int x, int y) {
    }

    public record FlowDetail(UUID id, String name, String description, String status, String triggerType, JsonNode triggerConfig,
                             UUID branchId, String entryNodeKey, int version, int runCount, List<NodeView> nodes,
                             List<Issue> issues, boolean canActivate) {
    }

    public record RunView(UUID id, UUID flowId, int flowVersion, UUID contactId, UUID dealId, String status, String currentNodeKey,
                          Instant startedAt, Instant lastAdvancedAt, Instant endedAt, String endReason) {
    }

    public record EventView(long id, String type, String nodeKey, JsonNode payload, Instant at) {
    }

    public record RunDetail(RunView run, List<EventView> events) {
    }

    public record Outcome(String result) {
    }

    /** A flow's row as stored */
    private record Row(UUID id, String name, String description, String status, String triggerType, JsonNode triggerConfig,
                       UUID branchId, String entryKey, int version, int runCount) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final BotSettingsService botSettings;
    private final FlowSettingsService flowSettings;
    private final ObjectMapper json;
    private final Clock clock;
    private final BusinessSettings business;
    private final FlowEngine engine;
    private final FlowMedia media;
    private final AiConfigService ai;

    public FlowService(JdbcTemplate jdbc, LeadAccess access, BotSettingsService botSettings, FlowSettingsService flowSettings,
                       ObjectMapper json, Clock clock, FlowEngine engine, FlowMedia media, AiConfigService ai,
                       BusinessSettings business) {
        this.business = business;
        this.ai = ai;
        this.engine = engine;
        this.media = media;
        this.jdbc = jdbc;
        this.access = access;
        this.botSettings = botSettings;
        this.flowSettings = flowSettings;
        this.json = json;
        this.clock = clock;
    }

    // ===== Reading =====

    /** Every flow but archived ones for managers and admins; a rep sees only the flows that are on (read only) */
    public List<FlowSummary> list(UserRef caller) {
        String only = caller.isManager() ? "" : "AND f.status = 'ACTIVE' ";
        Timestamp since = Timestamp.from(clock.instant().minus(Duration.ofDays(30)));
        return jdbc.query("SELECT f.id, f.name, f.description, f.status, f.trigger_type, f.branch_id, f.version, f.run_count, "
                        + "f.last_run_at, f.updated_at, (SELECT count(*) FROM flow_run r WHERE r.flow_id = f.id AND r.started_at >= ?) AS runs "
                        + "FROM flow f WHERE f.status <> 'ARCHIVED' " + only + "ORDER BY f.status = 'ACTIVE' DESC, f.updated_at DESC",
                (rs, i) -> new FlowSummary(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("description"),
                        rs.getString("status"), rs.getString("trigger_type"), rs.getObject("branch_id", UUID.class),
                        rs.getInt("version"), rs.getInt("run_count"), instant(rs, "last_run_at"), instant(rs, "updated_at"),
                        rs.getInt("runs")), since);
    }

    /** One flow with its steps. A rep may read a flow only while it is on, to watch how it works */
    public FlowDetail get(UserRef caller, UUID id) {
        Row row = loadRow(id);
        if (!caller.isManager() && !"ACTIVE".equals(row.status())) {
            throw ApiException.notFound();
        }
        return detail(row);
    }

    /** Runs of one flow, newest first, optionally one status. Paged. */
    public List<RunView> runs(UserRef caller, UUID id, String status, int page, int size) {
        access.requireManager(caller);
        loadRow(id);
        if (status != null && !RUN_STATUSES.contains(status)) {
            throw ApiException.badRequest("bad_status", "The run status is unknown");
        }
        int limit = Math.min(Math.max(size, 1), RUNS_PAGE_MAX);
        int offset = Math.max(page, 0) * limit;
        String where = status == null ? "" : " AND status = ?";
        List<Object> args = new ArrayList<>(List.of(id));
        if (status != null) {
            args.add(status);
        }
        args.add(limit);
        args.add(offset);
        return jdbc.query("SELECT id, flow_id, flow_version, contact_id, deal_id, status, current_node_key, started_at, "
                        + "last_advanced_at, ended_at, end_reason FROM flow_run WHERE flow_id = ?" + where
                        + " ORDER BY started_at DESC LIMIT ? OFFSET ?",
                (rs, i) -> runView(rs), args.toArray());
    }

    /** One run with its events, in the order they happened */
    public RunDetail run(UserRef caller, UUID runId) {
        access.requireManager(caller);
        List<RunView> runs = jdbc.query("SELECT id, flow_id, flow_version, contact_id, deal_id, status, current_node_key, started_at, "
                + "last_advanced_at, ended_at, end_reason FROM flow_run WHERE id = ?", (rs, i) -> runView(rs), runId);
        if (runs.isEmpty()) {
            throw ApiException.notFound();
        }
        List<EventView> events = jdbc.query("SELECT id, event_type, node_key, payload::text AS payload, created_at "
                + "FROM flow_run_event WHERE run_id = ? ORDER BY id", (rs, i) -> new EventView(rs.getLong("id"),
                rs.getString("event_type"), rs.getString("node_key"), tree(rs.getString("payload")), instant(rs, "created_at")), runId);
        return new RunDetail(runs.get(0), events);
    }

    /** What the builder's pickers offer: products, active doctors, active branches, approved templates */
    public Map<String, Object> sources(UserRef caller) {
        access.requireManager(caller);
        return Map.of(
                "products", jdbc.queryForList("SELECT code, label FROM skill WHERE type = 'PRODUCT' ORDER BY label"),
                "doctors", jdbc.queryForList("SELECT id, name, speciality, branch_id AS \"branchId\" FROM doctor WHERE active ORDER BY name"),
                "branches", jdbc.queryForList("SELECT id, name FROM branch WHERE active ORDER BY created_at"),
                "templates", jdbc.queryForList("SELECT id, name, language, body, variables::text AS variables FROM whatsapp_template "
                        + "WHERE status = 'APPROVED' AND enabled AND category <> 'AUTHENTICATION' ORDER BY name"));
    }

    // ===== Writing =====

    /** A new draft, from a starter or blank. Returns it with its issues. */
    @Transactional
    public FlowDetail create(UserRef caller, CreateBody body) {
        access.requireAdmin(caller);
        String starter = body == null || body.starter() == null ? "blank" : body.starter();
        if (!STARTERS.contains(starter)) {
            throw ApiException.badRequest("starter_unavailable", "This starter is not available yet");
        }
        String trigger = body == null || body.triggerType() == null
                ? ("lead_intake".equals(starter) ? "NEW_LEAD" : "MANUAL") : body.triggerType();
        checkTrigger(trigger);
        if ("lead_intake".equals(starter) && !"NEW_LEAD".equals(trigger)) {
            throw ApiException.badRequest("starter_trigger", "The Lead intake starter is for new leads");
        }
        UUID branch = body == null ? null : body.branchId();
        checkBranch(branch);
        String name = switch (starter) {
            case "lead_intake" -> FlowSettingsService.LEAD_INTAKE;
            case "booking" -> "Booking";
            case "call_permission" -> "Call permission";
            default -> "New flow";
        };
        if (body != null && body.name() != null && !body.name().isBlank()) {
            name = body.name();
        }
        name = checkName(name);

        Instant now = clock.instant();
        UUID by = caller.id();
        UUID id = jdbc.queryForObject("INSERT INTO flow (tenant_id, name, description, status, trigger_type, trigger_config, branch_id, "
                        + "entry_node_key, fallback_policy, created_by, updated_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'DRAFT', ?, '{}'::jsonb, ?, 'start', CAST(? AS jsonb), ?, ?, ?, ?) RETURNING id",
                UUID.class, tenant(), name, null, trigger, branch,
                "lead_intake".equals(starter) ? ROUTE_POLICY : "call_permission".equals(starter) ? CALL_POLICY : DEFAULT_POLICY, by, by,
                Timestamp.from(now), Timestamp.from(now));

        Map<String, ObjectNode> nodes = new java.util.LinkedHashMap<>();
        if ("lead_intake".equals(starter)) {
            for (Map.Entry<String, ObjectNode> e : flowSettings.leadIntakeNodes(botSettings.current()).entrySet()) {
                nodes.put(e.getKey(), e.getValue());
            }
        } else if ("booking".equals(starter)) {
            nodes.putAll(bookingNodes());
        } else if ("call_permission".equals(starter)) {
            nodes.putAll(callPermissionNodes());
        } else {
            nodes.put("start", json.createObjectNode().put("type", "start").put("next", "route"));
            nodes.put("route", json.createObjectNode().put("type", "route"));
        }
        int y = 0;
        for (Map.Entry<String, ObjectNode> e : nodes.entrySet()) {
            String type = e.getValue().remove("type").asText();
            insertNode(id, e.getKey(), type, e.getValue(), 0, y);
            y += 120;
        }
        return get(caller, id);
    }

    /** Saves a draft with its nodes. An active flow is refused: deactivate it first. Drafts save with issues. */
    @Transactional
    public FlowDetail save(UserRef caller, UUID id, FlowBody body) {
        access.requireAdmin(caller);
        Row row = loadRow(id);
        refuseIfLocked(row);
        if (body == null) {
            throw ApiException.badRequest("body_required", "Send the flow");
        }
        String name = checkName(body.name());
        String trigger = body.triggerType() == null ? row.triggerType() : body.triggerType();
        checkTrigger(trigger);
        checkBranch(body.branchId());
        JsonNode triggerConfig = body.triggerConfig() == null ? json.createObjectNode() : body.triggerConfig();
        List<NodeBody> incoming = body.nodes() == null ? List.of() : body.nodes();

        Instant now = clock.instant();
        jdbc.update("UPDATE flow SET name = ?, description = ?, trigger_type = ?, trigger_config = CAST(? AS jsonb), branch_id = ?, "
                        + "entry_node_key = ?, updated_by = ?, updated_at = ? WHERE id = ?",
                name, body.description(), trigger, triggerConfig.toString(), body.branchId(), body.entryNodeKey(),
                caller.id(), Timestamp.from(now), id);

        jdbc.update("DELETE FROM flow_node WHERE flow_id = ?", id);
        Set<String> saved = new HashSet<>();
        int index = 0;
        for (NodeBody n : incoming) {
            index++;
            // A key the database would refuse, or one used twice, is left out: the validator reports it
            if (n.key() == null || !KEY.matcher(n.key()).matches() || !saved.add(n.key())) {
                continue;
            }
            ObjectNode config = n.config() instanceof ObjectNode o ? o : json.createObjectNode();
            insertNode(id, n.key(), n.type() == null ? "" : n.type(), config,
                    n.x() == null ? 0 : n.x(), n.y() == null ? index * 120 : n.y());
        }
        // Pictures no step names any more go a day after their upload (plan 24)
        media.cleanUp();
        return get(caller, id);
    }

    /** Activates a flow that has no errors. Only one active new-lead flow per branch (and one for every branch). */
    @Transactional
    public FlowDetail activate(UserRef caller, UUID id) {
        access.requireAdmin(caller);
        Row row = loadRow(id);
        if ("ARCHIVED".equals(row.status())) {
            throw ApiException.conflict("flow_archived", "An archived flow cannot be activated");
        }
        if ("ACTIVE".equals(row.status())) {
            return detail(row);
        }
        if (!ACTIVATABLE_TRIGGERS.contains(row.triggerType())) {
            throw ApiException.badRequest("trigger_not_supported", "Keyword flows can't be turned on yet");
        }
        FlowDetail current = detail(row);
        if (!current.canActivate()) {
            throw ApiException.badRequest("flow_invalid", "The flow has problems that block activation; see its issues");
        }
        try {
            jdbc.update("UPDATE flow SET status = 'ACTIVE', version = version + 1, updated_by = ?, updated_at = ? WHERE id = ?",
                    caller.id(), Timestamp.from(clock.instant()), id);
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("lead_flow_taken", "Another active flow already answers new leads for this branch");
        }
        return get(caller, id);
    }

    /** Turns an active flow back into a draft. Runs already in progress carry on with the nodes they have. */
    @Transactional
    public FlowDetail deactivate(UserRef caller, UUID id) {
        access.requireAdmin(caller);
        Row row = loadRow(id);
        if ("ACTIVE".equals(row.status())) {
            // An active flow that hands over to this one would fail every hand-over (flow_unavailable)
            List<String> users = jdbc.queryForList("SELECT DISTINCT f.name FROM flow f JOIN flow_node n ON n.flow_id = f.id "
                    + "WHERE f.status = 'ACTIVE' AND f.id <> ? AND n.node_type = 'start_flow' AND n.config->>'flow' = ? ORDER BY f.name",
                    String.class, id, id.toString());
            if (!users.isEmpty()) {
                throw ApiException.conflict("flow_in_use", "Turn off the flow that hands over to this one first: " + String.join(", ", users));
            }
            jdbc.update("UPDATE flow SET status = 'DRAFT', updated_by = ?, updated_at = ? WHERE id = ?",
                    caller.id(), Timestamp.from(clock.instant()), id);
        }
        return get(caller, id);
    }

    /** A copy as a draft, with the same steps */
    @Transactional
    public FlowDetail duplicate(UserRef caller, UUID id) {
        access.requireAdmin(caller);
        Row row = loadRow(id);
        String name = checkName(row.name() + " (copy)");
        Instant now = clock.instant();
        Timestamp at = Timestamp.from(now);
        UUID copy = jdbc.queryForObject("INSERT INTO flow (tenant_id, name, description, status, trigger_type, trigger_config, branch_id, "
                        + "entry_node_key, fallback_policy, created_by, updated_by, created_at, updated_at) "
                        + "SELECT tenant_id, ?, description, 'DRAFT', trigger_type, trigger_config, branch_id, entry_node_key, "
                        + "fallback_policy, ?, ?, ?, ? FROM flow WHERE id = ? RETURNING id",
                UUID.class, name, caller.id(), caller.id(), at, at, id);
        jdbc.update("INSERT INTO flow_node (flow_id, node_key, node_type, config, position_x, position_y) "
                + "SELECT ?, node_key, node_type, config, position_x, position_y FROM flow_node WHERE flow_id = ?", copy, id);
        return get(caller, copy);
    }

    /** Deletes a flow with no runs; one with runs is archived so its history stays. An active flow is refused. */
    @Transactional
    public Outcome delete(UserRef caller, UUID id) {
        access.requireAdmin(caller);
        Row row = loadRow(id);
        if ("ACTIVE".equals(row.status())) {
            throw ApiException.conflict("flow_active", "Deactivate the flow before deleting it");
        }
        Integer runs = jdbc.queryForObject("SELECT count(*) FROM flow_run WHERE flow_id = ?", Integer.class, id);
        if (runs != null && runs > 0) {
            jdbc.update("UPDATE flow SET status = 'ARCHIVED', updated_by = ?, updated_at = ? WHERE id = ?",
                    caller.id(), Timestamp.from(clock.instant()), id);
            return new Outcome("archived");
        }
        jdbc.update("DELETE FROM flow WHERE id = ?", id);
        return new Outcome("deleted");
    }

    // ===== Helpers =====

    private void refuseIfLocked(Row row) {
        if ("ACTIVE".equals(row.status())) {
            throw ApiException.conflict("flow_active", "Deactivate the flow before changing it");
        }
        if ("ARCHIVED".equals(row.status())) {
            throw ApiException.conflict("flow_archived", "An archived flow cannot be changed");
        }
    }

    private FlowDetail detail(Row row) {
        List<NodeView> nodes = nodes(row.id());
        List<Node> checkable = nodes.stream().map(n -> new Node(n.key(), n.type(), n.config())).toList();
        List<Issue> issues = new ArrayList<>(FlowValidator.validate(row.triggerType(), row.triggerConfig(), row.entryKey(), checkable));
        issues.addAll(keywordClashes(row));
        issues.addAll(buttonClashes(row));
        issues.addAll(handOverTargets(row.id(), checkable));
        issues.addAll(aiStepsWithoutAgent(checkable));
        boolean canActivate = issues.stream().noneMatch(i -> "error".equals(i.severity()))
                && !"ARCHIVED".equals(row.status());
        return new FlowDetail(row.id(), row.name(), row.description(), row.status(), row.triggerType(), row.triggerConfig(),
                row.branchId(), row.entryKey(), row.version(), row.runCount(), nodes, issues, canActivate);
    }

    /** An AI step needs the agent switched on. Without it the step works, but every customer goes straight to a person. */
    private List<Issue> aiStepsWithoutAgent(List<Node> nodes) {
        List<Node> steps = nodes.stream().filter(n -> "ai_reply".equals(n.type())).toList();
        if (steps.isEmpty() || ai.isLive()) {
            return List.of();
        }
        return steps.stream().map(n -> new Issue("error", n.key(), "ai_not_configured", "Set up the AI agent and turn it on first")).toList();
    }

    /**
     * Each hand-over step must point at a flow that is on: the engine refuses a draft or archived target and routes the lead
     * (flow_unavailable). Errors, so the flow cannot be turned on before the flows it hands over to.
     */
    private List<Issue> handOverTargets(UUID self, List<Node> nodes) {
        List<Issue> out = new ArrayList<>();
        for (Node n : nodes) {
            if (!"start_flow".equals(n.type()) || n.config() == null) {
                continue;
            }
            String target = n.config().path("flow").asText("");
            if (!target.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}") || target.equalsIgnoreCase(self.toString())) {
                continue; // no_flow is the validator's; a hand-over to itself fails at run time as same_flow
            }
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT name, status FROM flow WHERE id = CAST(? AS uuid)", target);
            if (rows.isEmpty() || "ARCHIVED".equals(rows.get(0).get("status"))) {
                out.add(new Issue("error", n.key(), "target_gone", "The flow this step hands over to no longer exists"));
            } else if (!"ACTIVE".equals(rows.get(0).get("status"))) {
                out.add(new Issue("error", n.key(), "target_off",
                        "This step hands over to \"" + rows.get(0).get("name") + "\", which is off. Turn it on first"));
            }
        }
        return out;
    }

    /**
     * A template-reply flow may not start on a button another active template-reply flow of the same branch (or of every
     * branch) starts on: a tap must start one flow
     */
    private List<Issue> buttonClashes(Row row) {
        if (!"TEMPLATE_REPLY".equals(row.triggerType())) {
            return List.of();
        }
        Set<String> mine = FlowLogic.tapButtons(row.triggerConfig());
        List<Issue> out = new ArrayList<>();
        for (Map<String, Object> other : jdbc.queryForList("SELECT name, trigger_config::text AS tc FROM flow WHERE status = 'ACTIVE' "
                + "AND trigger_type = 'TEMPLATE_REPLY' AND id <> ? AND (branch_id IS NULL OR CAST(? AS uuid) IS NULL OR branch_id = ?)",
                row.id(), row.branchId(), row.branchId())) {
            for (String b : FlowLogic.tapButtons(tree((String) other.get("tc")))) {
                if (mine.contains(b)) {
                    out.add(new Issue("error", null, "button_in_use",
                            "The button \"" + b + "\" already starts the active flow \"" + other.get("name") + "\""));
                }
            }
        }
        return out;
    }

    /** The Booking starter: doctor, day, time, book, confirmation; a taken time asks the day again; no free time goes to a rep */
    private Map<String, ObjectNode> bookingNodes() {
        Map<String, ObjectNode> n = new java.util.LinkedHashMap<>();
        n.put("start", step("start").put("next", "ask_doctor"));
        n.put("ask_doctor", step("send_list").put("source", "doctors").put("save_to", "lead.doctor").put("when_one", "pick")
                .put("text", business.ask("Which doctor would you like to see?", "Who would you like to see?")).put("button_label", "Choose")
                .put("next", "ask_day").put("empty_next", "no_slots"));
        n.put("ask_day", step("send_list").put("source", "days").put("save_to", "vars.day")
                .put("text", "Which day would you like to visit?").put("button_label", "Choose")
                .put("next", "ask_slot").put("empty_next", "no_slots"));
        n.put("ask_slot", step("send_list").put("source", "slots").put("save_to", "vars.slot")
                .put("text", "Which time suits you?").put("button_label", "Choose").put("next", "book"));
        n.put("book", step("book_appointment").put("next", "confirm").put("fail_next", "slot_taken"));
        n.put("confirm", step("send_message").put("next", "route")
                .put("text", "Your appointment with {{appointment.doctor}} is booked for {{appointment.datetime}}. Please arrive 10 minutes early."));
        n.put("slot_taken", step("send_message").put("next", "ask_day")
                .put("text", "Sorry, that time was just taken. Please choose another day and time."));
        n.put("no_slots", step("send_message").put("next", "route")
                .put("text", "We could not find a free time right now. Our team will contact you to fix your appointment."));
        n.put("route", step("route"));
        return n;
    }

    /** The Call permission starter: ask to call, wait for the answer; either way a rep follows (Allow also gives the owner a call task) */
    private Map<String, ObjectNode> callPermissionNodes() {
        Map<String, ObjectNode> n = new java.util.LinkedHashMap<>();
        n.put("start", step("start").put("next", "ask_call"));
        n.put("ask_call", step("ask_call_permission").put("next", "wait_call")
                .put("text", "May we call you on WhatsApp? It is the quickest way to answer your questions."));
        n.put("wait_call", step("wait_call_permission").put("accept_next", "thanks").put("reject_next", "no_call"));
        n.put("thanks", step("send_message").put("next", "route").put("text", "Thank you. Our team will call you shortly."));
        n.put("no_call", step("send_message").put("next", "route").put("text", "No problem. We will keep talking here on WhatsApp."));
        n.put("route", step("route"));
        return n;
    }

    private ObjectNode step(String type) {
        return json.createObjectNode().put("type", type);
    }

    // ===== A rep starts a flow =====

    /** The flows a rep can start for this lead: ACTIVE MANUAL flows of every branch or the lead's branch */
    public List<Map<String, Object>> startable(UserRef caller, UUID dealId) {
        access.requireView(caller, dealId);
        return jdbc.queryForList("SELECT id, name, description FROM flow WHERE status = 'ACTIVE' AND trigger_type = 'MANUAL' "
                + "AND (branch_id IS NULL OR branch_id = (SELECT branch_id FROM deals WHERE id = ?)) ORDER BY name", dealId);
    }

    /**
     * A rep (the lead's owner, or a manager) starts an ACTIVE MANUAL flow for an open lead. Its first messages are free-form,
     * so the customer must have written in the last 24 hours. The customer's current run ends (TAKEN_OVER).
     */
    @Transactional
    public Map<String, Object> startForLead(UserRef caller, UUID dealId, UUID flowId) {
        access.requireView(caller, dealId);
        if (flowId == null) {
            throw ApiException.badRequest("no_flow", "Choose the flow to start");
        }
        List<Map<String, Object>> lead = jdbc.queryForList("SELECT status, branch_id FROM deals WHERE id = ?", dealId);
        if (lead.isEmpty()) {
            throw ApiException.notFound();
        }
        if (!"open".equals(lead.get(0).get("status"))) {
            throw ApiException.conflict("lead_closed", "The lead is closed");
        }
        Row row = loadRow(flowId);
        if (!"ACTIVE".equals(row.status()) || !"MANUAL".equals(row.triggerType())
                || (row.branchId() != null && !row.branchId().equals(lead.get(0).get("branch_id")))) {
            throw ApiException.badRequest("flow_not_startable", "Only an active flow that starts when handed over can be started from a lead");
        }
        Instant now = clock.instant();
        if (!engine.windowOpen(dealId, now)) {
            throw ApiException.conflict("window_closed", "The customer has not written in the last 24 hours, so a flow can't start. Send a template first.");
        }
        UUID runId = engine.startForLead(flowId, dealId, caller.id(), now);
        Map<String, Object> out = new java.util.HashMap<>();
        out.put("runId", runId);
        out.put("status", runId == null ? null : jdbc.queryForObject("SELECT status FROM flow_run WHERE id = ?", String.class, runId));
        return out;
    }

    /** A keyword trigger may not share a keyword with another active flow */
    private List<Issue> keywordClashes(Row row) {
        if (!"KEYWORD".equals(row.triggerType())) {
            return List.of();
        }
        Set<String> mine = keywords(row.triggerConfig());
        List<Issue> out = new ArrayList<>();
        for (Map<String, Object> other : jdbc.queryForList("SELECT name, trigger_config::text AS tc FROM flow "
                + "WHERE status = 'ACTIVE' AND trigger_type = 'KEYWORD' AND id <> ?", row.id())) {
            for (String word : keywords(tree((String) other.get("tc")))) {
                if (mine.contains(word)) {
                    out.add(new Issue("error", null, "keyword_in_use",
                            "The keyword \"" + word + "\" is already used by the active flow \"" + other.get("name") + "\""));
                }
            }
        }
        return out;
    }

    static Set<String> keywords(JsonNode config) {
        Set<String> out = new HashSet<>();
        JsonNode list = config == null ? null : config.path("keywords");
        if (list != null && list.isArray()) {
            for (JsonNode k : list) {
                String word = k.asText("").trim().toLowerCase(Locale.ROOT);
                if (!word.isEmpty()) {
                    out.add(word);
                }
            }
        }
        return out;
    }

    private List<NodeView> nodes(UUID flowId) {
        return jdbc.query("SELECT node_key, node_type, config::text AS config, position_x, position_y FROM flow_node "
                        + "WHERE flow_id = ? ORDER BY position_y, node_key",
                (rs, i) -> new NodeView(rs.getString("node_key"), rs.getString("node_type"), tree(rs.getString("config")),
                        rs.getInt("position_x"), rs.getInt("position_y")), flowId);
    }

    private void insertNode(UUID flowId, String key, String type, JsonNode config, int x, int y) {
        jdbc.update("INSERT INTO flow_node (flow_id, node_key, node_type, config, position_x, position_y) "
                + "VALUES (?, ?, ?, CAST(? AS jsonb), ?, ?)", flowId, key, type, config.toString(), x, y);
    }

    private Row loadRow(UUID id) {
        List<Row> rows = jdbc.query("SELECT id, name, description, status, trigger_type, trigger_config::text AS tc, branch_id, "
                        + "entry_node_key, version, run_count FROM flow WHERE id = ?",
                (rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("description"),
                        rs.getString("status"), rs.getString("trigger_type"), tree(rs.getString("tc")),
                        rs.getObject("branch_id", UUID.class), rs.getString("entry_node_key"), rs.getInt("version"),
                        rs.getInt("run_count")), id);
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        return rows.get(0);
    }

    private void checkTrigger(String trigger) {
        if (trigger == null || !TRIGGERS.contains(trigger)) {
            throw ApiException.badRequest("bad_trigger", "The trigger is unknown");
        }
    }

    private void checkBranch(UUID branch) {
        if (branch != null && !Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM branch WHERE id = ?)", Boolean.class, branch))) {
            throw ApiException.badRequest("bad_branch", "The branch does not exist");
        }
    }

    private static String checkName(String raw) {
        String name = raw == null ? "" : raw.trim();
        if (name.isEmpty()) {
            throw ApiException.badRequest("name_required", "The flow needs a name");
        }
        if (name.length() > NAME_MAX) {
            throw ApiException.badRequest("name_long", "The name is longer than " + NAME_MAX + " characters");
        }
        return name;
    }

    private static RunView runView(ResultSet rs) throws SQLException {
        return new RunView(rs.getObject("id", UUID.class), rs.getObject("flow_id", UUID.class), rs.getInt("flow_version"),
                rs.getObject("contact_id", UUID.class), rs.getObject("deal_id", UUID.class), rs.getString("status"),
                rs.getString("current_node_key"), instant(rs, "started_at"), instant(rs, "last_advanced_at"),
                instant(rs, "ended_at"), rs.getString("end_reason"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }

    private JsonNode tree(String text) {
        try {
            return text == null ? json.createObjectNode() : json.readTree(text);
        } catch (Exception e) {
            return json.createObjectNode();
        }
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
