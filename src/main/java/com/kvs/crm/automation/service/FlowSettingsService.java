package com.kvs.crm.automation.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.business.BusinessSettings;
import com.kvs.crm.automation.service.BotSettingsService.Texts;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Which engine answers a new lead (plan 16): the fixed bot (BOT, the default) or the flows (FLOW). Turning flows on
 * creates the "Lead intake" flow from the Bot page's texts when the tenant has no active new-lead flow, so the customer
 * is asked the same questions as before.
 */
@Service
public class FlowSettingsService {

    public static final String LEAD_INTAKE = "Lead intake";
    static final String DOCTOR_QUESTION_HI = "आप किस डॉक्टर से मिलना चाहेंगे?";
    /** The Hindi question for a business that is not a hospital (docs/plans/40-business-type.md) */
    static final String PERSON_QUESTION_HI = "आप किससे मिलना चाहेंगे?";
    static final String PRODUCT_QUESTION_HI = "आप किस उत्पाद में रुचि रखते हैं?";
    static final String BRANCH_QUESTION_HI = "आप किस शाखा में आना चाहेंगे?";

    public record EngineBody(String engine) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final BotSettingsService botSettings;
    private final ObjectMapper json;
    private final Clock clock;
    private final BusinessSettings business;

    public FlowSettingsService(JdbcTemplate jdbc, LeadAccess access, BotSettingsService botSettings, ObjectMapper json, Clock clock,
                               BusinessSettings business) {
        this.business = business;
        this.jdbc = jdbc;
        this.access = access;
        this.botSettings = botSettings;
        this.json = json;
        this.clock = clock;
    }

    /** Whether new leads go through flows. Read on every new lead, so it does not check who is asking. */
    public boolean useFlows() {
        List<String> rows = jdbc.queryForList("SELECT engine FROM flow_settings WHERE tenant_id = ?", String.class, tenant());
        return !rows.isEmpty() && "FLOW".equals(rows.get(0));
    }

    /** Managers can read which engine is on (the Flows page shows it read-only); only admins change it. */
    public Map<String, Object> engine(UserRef caller) {
        access.requireManager(caller);
        return describe();
    }

    @Transactional
    public Map<String, Object> setEngine(UserRef caller, EngineBody body) {
        access.requireAdmin(caller);
        String engine = body == null || body.engine() == null ? "" : body.engine().trim().toUpperCase();
        if (!"BOT".equals(engine) && !"FLOW".equals(engine)) {
            throw ApiException.badRequest("bad_engine", "The engine is BOT or FLOW");
        }
        Instant now = clock.instant();
        if ("FLOW".equals(engine)) {
            ensureLeadIntake(caller.id(), now);
        }
        jdbc.update("INSERT INTO flow_settings (tenant_id, engine, updated_at, updated_by) VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT (tenant_id) DO UPDATE SET engine = EXCLUDED.engine, updated_at = EXCLUDED.updated_at, updated_by = EXCLUDED.updated_by",
                tenant(), engine, Timestamp.from(now), caller.id());
        return describe();
    }

    /**
     * The active new-lead flow for every branch, created from the Bot page's texts when there is none. Returns its id.
     */
    public UUID ensureLeadIntake(UUID by, Instant now) {
        List<UUID> existing = jdbc.queryForList("SELECT id FROM flow WHERE status = 'ACTIVE' AND trigger_type = 'NEW_LEAD' AND branch_id IS NULL",
                UUID.class);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        Timestamp at = Timestamp.from(now);
        // Same behaviour as the bot: free text or a reply that matches nothing routes at once; silence for 2 minutes routes
        UUID flow = jdbc.queryForObject("INSERT INTO flow (tenant_id, name, description, status, trigger_type, entry_node_key, fallback_policy, "
                        + "created_by, updated_by, created_at, updated_at) VALUES (?, ?, ?, 'ACTIVE', 'NEW_LEAD', 'start', "
                        + "'{\"onUnknownReply\":\"ROUTE\",\"maxReprompts\":0,\"timeoutMinutes\":2,\"onExhaust\":\"ROUTE\"}'::jsonb, ?, ?, ?, ?) RETURNING id",
                UUID.class, tenant(), LEAD_INTAKE, "Language, product, branch and doctor, then the lead goes to a rep (the former bot)",
                by, by, at, at);
        int y = 0;
        for (Map.Entry<String, ObjectNode> node : leadIntakeNodes(botSettings.current()).entrySet()) {
            jdbc.update("INSERT INTO flow_node (flow_id, node_key, node_type, config, position_x, position_y) VALUES (?, ?, ?, CAST(? AS jsonb), 0, ?)",
                    flow, node.getKey(), node.getValue().remove("type").asText(), node.getValue().toString(), y);
            y += 120;
        }
        return flow;
    }

    /**
     * The Lead intake steps, in order, keyed by node_key. Each value holds its "type" (removed before saving) and config.
     * The language and product questions are the admin's texts from the Bot page.
     */
    Map<String, ObjectNode> leadIntakeNodes(BotSettingsService.Texts texts) {
        Map<String, ObjectNode> nodes = new LinkedHashMap<>();
        nodes.put("start", node("start").put("next", "is_open"));

        // Outside business hours, the customer is first told when the business opens (the Bot page's after-hours text,
        // with its {hours} and {opening} written as the flow's fields), then asked the questions as usual
        nodes.put("is_open", node("condition").put("subject", "business.open").put("operator", "equals").put("value", "true")
                .put("true_next", "ask_language").put("false_next", "after_hours_text"));
        ObjectNode afterHours = node("send_message").put("next", "ask_language");
        afterHours.put("text", flowAfterHoursText(texts.afterHoursText()));
        nodes.put("after_hours_text", afterHours);

        ObjectNode language = node("send_buttons").put("save_to", "contact.language");
        language.put("text", texts.languageQuestion());
        ArrayNode buttons = language.putArray("buttons");
        buttons.add(json.createObjectNode().put("reply_id", "lang:en").put("value", "en").put("next", "ask_product")
                .put("title", texts.labelEnglish()));
        buttons.add(json.createObjectNode().put("reply_id", "lang:hi").put("value", "hi").put("next", "ask_product")
                .put("title", texts.labelHindi()));
        buttons.add(json.createObjectNode().put("reply_id", "lang:other").put("value", "other").put("next", "ask_product")
                .put("title", texts.labelOther()));
        nodes.put("ask_language", language);

        // Then the branch, before the doctor: a doctor works at one branch, so the doctor list is that branch's doctors
        ObjectNode product = node("send_list").put("source", "products").put("save_to", "lead.product")
                .put("next", "ask_branch").put("empty_next", "ask_branch");
        product.put("text", texts.productQuestion());
        product.put("button_label", "Choose");
        nodes.put("ask_product", product);

        // Asked only with 2 or more active branches; the lead's branch is the one it is moved to, or its own
        ObjectNode branch = node("send_list").put("source", "branches").put("save_to", "lead.branch").put("when_one", "skip")
                .put("next", "ask_doctor").put("empty_next", "ask_doctor");
        branch.put("text", texts.branchQuestion());
        branch.put("button_label", "Choose");
        nodes.put("ask_branch", branch);

        // The doctors of the product at the lead's branch. With one of them, the lead gets that doctor without a question (as the bot did)
        ObjectNode doctor = node("send_list").put("source", "doctors").put("save_to", "lead.doctor").put("when_one", "pick")
                .put("next", "route").put("empty_next", "route");
        doctor.put("text", business.ask(BotService.DOCTOR_QUESTION, BotService.PERSON_QUESTION));
        doctor.put("button_label", "Choose");
        nodes.put("ask_doctor", doctor);

        nodes.put("route", node("route"));
        return nodes;
    }

    /** The Bot page's after-hours text with its {hours} and {opening} as the flow's {{business.hours}} and {{business.opening}} */
    static String flowAfterHoursText(String botText) {
        return botText.replace("{hours}", "{{business.hours}}").replace("{opening}", "{{business.opening}}");
    }

    private Map<String, Object> describe() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("engine", useFlows() ? "FLOW" : "BOT");
        List<UUID> lead = jdbc.queryForList("SELECT id FROM flow WHERE status = 'ACTIVE' AND trigger_type = 'NEW_LEAD' AND branch_id IS NULL",
                UUID.class);
        m.put("leadFlowId", lead.isEmpty() ? null : lead.get(0));
        return m;
    }

    private ObjectNode node(String type) {
        return json.createObjectNode().put("type", type);
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
