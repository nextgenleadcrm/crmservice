package com.kvs.crm.automation.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Checks a flow before it is saved or activated (plan 16, "Validator"). Errors block activation; warnings do not.
 * Pure: it reads only the nodes it is given, so it is unit tested without a database. Saving checks the nodes that
 * are in the flow; keyword uniqueness across active flows is checked by FlowService.
 */
public final class FlowValidator {

    /** One step of a flow: its key, its type and its config (the same JSON the engine reads) */
    public record Node(String key, String type, JsonNode config) {
    }

    /** A problem: severity is "error" (blocks activation) or "warning" */
    public record Issue(String severity, String nodeKey, String code, String message) {
    }

    static final String ERROR = "error";
    static final String WARNING = "warning";

    static final Set<String> TYPES = Set.of("start", "send_message", "send_link", "send_image", "send_document", "send_buttons", "send_list", "collect_input", "ai_reply", "condition", "set_field", "book_appointment",
            "ask_call_permission", "wait_call_permission", "send_template", "start_flow", "route", "end");
    /** Steps that wait for the customer; a loop must pass through one of them */
    static final Set<String> WAITING = Set.of("send_buttons", "send_list", "collect_input", "ai_reply", "wait_call_permission");
    /** The languages a send_template step can pick (the tenant's templates are English or Hindi) */
    static final Set<String> TEMPLATE_LANGUAGES = Set.of("en", "hi");
    static final Set<String> SUBJECTS = Set.of("contact.language", "lead.product", "lead.doctor", "count.doctors", "count.branches",
            "business.open");
    static final Set<String> OPERATORS = Set.of("equals", "not_equals", "present", "absent", "gte");
    /** Operators that compare against a value, so the value is required */
    static final Set<String> NEEDS_VALUE = Set.of("equals", "not_equals", "gte");
    static final Set<String> FIELDS = Set.of("contact.language", "lead.product", "lead.doctor", "lead.branch", "lead.quantity");
    static final Set<String> SOURCES = Set.of("static", "products", "doctors", "branches", "days", "slots");
    static final Pattern KEY = Pattern.compile("^[a-z0-9_]{1,40}$");
    /** Meta allows 3 reply buttons per message */
    static final int MAX_BUTTONS = 3;
    /** Meta's limit for a picture's caption */
    static final int CAPTION_MAX = 1024;
    /** What an admin may write for one AI step; the hospital's own text belongs in the AI setup */
    static final int AI_INSTRUCTIONS_MAX = 2000;

    private FlowValidator() {
    }

    /**
     * Every problem with the flow. triggerType is the flow's trigger; triggerConfig holds the keywords for KEYWORD;
     * entryKey must name a start step.
     */
    public static List<Issue> validate(String triggerType, JsonNode triggerConfig, String entryKey, List<Node> nodes) {
        List<Issue> out = new ArrayList<>();
        Map<String, Node> byKey = new LinkedHashMap<>();
        for (Node n : nodes) {
            if (n.key() == null || !KEY.matcher(n.key()).matches()) {
                out.add(new Issue(ERROR, n.key(), "bad_key", "A step key is lowercase letters, digits or _ (40 characters at most)"));
                continue;
            }
            if (byKey.containsKey(n.key())) {
                out.add(new Issue(ERROR, n.key(), "duplicate_key", "Two steps have the same key"));
                continue;
            }
            byKey.put(n.key(), n);
        }

        // Entry: one start step, where the flow begins
        Node entry = entryKey == null ? null : byKey.get(entryKey);
        if (entry == null) {
            out.add(new Issue(ERROR, entryKey, "no_entry", "The flow has no start step"));
        } else if (!"start".equals(entry.type())) {
            out.add(new Issue(ERROR, entryKey, "entry_not_start", "The first step must be a Start step"));
        }

        for (Node n : byKey.values()) {
            checkContent(n, out);
            for (String target : outgoing(n)) {
                if (target == null) {
                    out.add(new Issue(ERROR, n.key(), "missing_target", "A step is not connected to the next step"));
                } else if (!byKey.containsKey(target)) {
                    out.add(new Issue(ERROR, n.key(), "missing_target", "A step points at a step that does not exist"));
                }
            }
        }

        // Reachability from the entry (only meaningful when there is an entry)
        Set<String> reachable = new HashSet<>();
        if (entry != null) {
            Deque<String> queue = new ArrayDeque<>();
            queue.add(entry.key());
            reachable.add(entry.key());
            while (!queue.isEmpty()) {
                Node n = byKey.get(queue.poll());
                for (String target : outgoing(n)) {
                    if (target != null && byKey.containsKey(target) && reachable.add(target)) {
                        queue.add(target);
                    }
                }
            }
            for (Node n : byKey.values()) {
                if (!reachable.contains(n.key())) {
                    out.add(new Issue(WARNING, n.key(), "unreachable", "No path from the start leads here"));
                }
            }
            checkLoopsAndChains(entry, byKey, out);
        }

        if ("NEW_LEAD".equals(triggerType)) {
            // A new lead must reach a rep: a path that ends in End leaves the lead with nobody
            for (String key : reachable) {
                if ("end".equals(byKey.get(key).type())) {
                    out.add(new Issue(ERROR, key, "must_route", "A new-lead flow must end in Route to rep, not End"));
                }
            }
        }
        if ("TEMPLATE_REPLY".equals(triggerType) && FlowLogic.tapButtons(triggerConfig).isEmpty()) {
            out.add(new Issue(ERROR, null, "no_buttons", "Add the template button text that starts the flow"));
        }
        if ("KEYWORD".equals(triggerType)) {
            JsonNode keywords = triggerConfig == null ? null : triggerConfig.path("keywords");
            if (keywords == null || !keywords.isArray() || keywords.isEmpty()) {
                out.add(new Issue(ERROR, null, "no_keywords", "Add at least one keyword that starts the flow"));
            }
        }
        return out;
    }

    /** Where a step can go next. A missing required target is null. */
    static List<String> outgoing(Node n) {
        JsonNode c = n.config() == null ? null : n.config();
        List<String> t = new ArrayList<>();
        if (c == null) {
            return t;
        }
        switch (n.type() == null ? "" : n.type()) {
            case "start", "send_message", "send_link", "send_image", "send_document", "set_field", "collect_input", "ask_call_permission", "send_template" -> t.add(ref(c, "next"));
            case "wait_call_permission" -> {
                t.add(ref(c, "accept_next"));
                t.add(ref(c, "reject_next"));
            }
            case "ai_reply" -> {
                t.add(ref(c, "next"));
                t.add(ref(c, "handoff_next"));
            }
            case "book_appointment" -> {
                t.add(ref(c, "next"));
                if (c.hasNonNull("fail_next")) {
                    t.add(c.get("fail_next").asText());
                }
            }
            case "condition" -> {
                t.add(ref(c, "true_next"));
                t.add(ref(c, "false_next"));
            }
            case "send_buttons" -> {
                for (JsonNode b : c.path("buttons")) {
                    t.add(b.hasNonNull("next") ? b.get("next").asText() : ref(c, "next"));
                }
            }
            case "send_list" -> {
                if ("static".equals(c.path("source").asText("static"))) {
                    for (JsonNode r : c.path("rows")) {
                        t.add(r.hasNonNull("next") ? r.get("next").asText() : ref(c, "next"));
                    }
                }
                if (!"static".equals(c.path("source").asText("static")) || c.path("rows").isEmpty()) {
                    t.add(ref(c, "next"));
                }
                if (c.hasNonNull("empty_next")) {
                    t.add(c.get("empty_next").asText());
                }
            }
            default -> {
                // route and end have no next step
            }
        }
        return t;
    }

    /** Checks one step's own content: its type, texts, buttons, rows, conditions and fields */
    static void checkContent(Node n, List<Issue> out) {
        String key = n.key();
        String type = n.type() == null ? "" : n.type();
        if (!TYPES.contains(type)) {
            out.add(new Issue(ERROR, key, "bad_type", "Unknown step type"));
            return;
        }
        JsonNode c = n.config() == null ? null : n.config();
        if (c == null) {
            return;
        }
        if (type.equals("send_message") || type.equals("send_link") || type.equals("send_buttons") || type.equals("send_list") || type.equals("collect_input")) {
            checkText(key, c.get("text"), "text_missing", "The message text is empty", out);
        }
        switch (type) {
            case "send_buttons" -> {
                checkButtons(key, c.path("buttons"), out);
                // Plan 24: an optional picture above the question; when the step names one, it must be an uploaded picture
                if (c.hasNonNull("image_id") && FlowLogic.uuidOrNull(c.path("image_id").asText("")) == null) {
                    out.add(new Issue(ERROR, key, "no_image", "Add the picture again, or remove it"));
                }
            }
            case "send_list" -> {
                String source = c.path("source").asText("static");
                if (!SOURCES.contains(source)) {
                    out.add(new Issue(ERROR, key, "bad_source", "The list source is unknown"));
                } else if ("static".equals(source)) {
                    checkRows(key, c.path("rows"), out);
                }
                if (c.path("button_label").isMissingNode()) {
                    out.add(new Issue(WARNING, key, "label_missing", "The list button label is empty; it will read Choose"));
                }
            }
            case "condition" -> {
                String subject = c.path("subject").asText("");
                if (!SUBJECTS.contains(subject)) {
                    out.add(new Issue(ERROR, key, "bad_subject", "The condition checks something the flow cannot read"));
                }
                String op = c.path("operator").asText("equals");
                if (!OPERATORS.contains(op)) {
                    out.add(new Issue(ERROR, key, "bad_operator", "The condition operator is unknown"));
                } else if (NEEDS_VALUE.contains(op) && !c.hasNonNull("value")) {
                    out.add(new Issue(ERROR, key, "value_missing", "The condition needs a value to compare with"));
                }
            }
            case "start_flow" -> {
                // Ends this flow: the customer carries on in the other flow, which must end in Route to rep
                String target = c.path("flow").asText("");
                if (!target.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
                    out.add(new Issue(ERROR, key, "no_flow", "Pick the flow to hand the customer over to"));
                }
            }
            case "send_image" -> {
                // Plan 24: the picture is uploaded from the editor, which keeps its id; the caption is optional
                if (FlowLogic.uuidOrNull(c.path("image_id").asText("")) == null) {
                    out.add(new Issue(ERROR, key, "no_image", "Add the picture to send"));
                }
                if (FlowLogic.text(c.get("caption")).length() > CAPTION_MAX) {
                    out.add(new Issue(ERROR, key, "caption_too_long", "The caption is longer than 1024 characters"));
                }
            }
            case "send_document" -> {
                // Plan 24: the PDF is uploaded from the editor, which keeps its id; the caption is optional
                if (FlowLogic.uuidOrNull(c.path("document_id").asText("")) == null) {
                    out.add(new Issue(ERROR, key, "no_document", "Add the PDF to send"));
                }
                if (FlowLogic.text(c.get("caption")).length() > CAPTION_MAX) {
                    out.add(new Issue(ERROR, key, "caption_too_long", "The caption is longer than 1024 characters"));
                }
            }
            case "send_link" -> {
                // Plan 24: an https link, and a button label (20 characters) unless it is sent as a link preview
                if (!FlowLogic.linkOk(c.path("url").asText(""))) {
                    out.add(new Issue(ERROR, key, "bad_url", "Enter a link that starts with https://"));
                }
                String style = c.path("style").asText("button");
                if (!"button".equals(style) && !"preview".equals(style)) {
                    out.add(new Issue(ERROR, key, "bad_style", "The link is sent as a button or with a preview"));
                } else if ("button".equals(style)) {
                    String label = FlowLogic.text(c.get("button_label"));
                    if (label.isBlank()) {
                        out.add(new Issue(ERROR, key, "label_missing", "The button label is empty"));
                    } else if (label.length() > FlowEngine.BUTTON_TITLE_MAX) {
                        out.add(new Issue(ERROR, key, "label_too_long", "The button label is longer than 20 characters"));
                    }
                }
            }
            case "ask_call_permission" -> checkText(key, c.get("text"), "text_missing", "The question is empty", out);
            case "send_template" -> {
                if (c.path("template").asText("").isBlank()) {
                    out.add(new Issue(ERROR, key, "no_template", "Pick the approved template to send"));
                }
                if (!TEMPLATE_LANGUAGES.contains(c.path("language").asText("en"))) {
                    out.add(new Issue(ERROR, key, "bad_language", "The template language is English or Hindi"));
                }
            }
            case "collect_input" -> {
                String saveTo = c.path("save_to").asText("");
                boolean var = saveTo.startsWith("vars.") && KEY.matcher(saveTo.substring("vars.".length())).matches()
                        && saveTo.length() - "vars.".length() <= 30;
                if (!FlowEngine.INPUT_MAX.containsKey(saveTo) && !var) {
                    out.add(new Issue(ERROR, key, "bad_save_to", "Choose where the answer is saved: size, delivery address or a flow value"));
                } else if (c.has("min_length")) {
                    int min = c.path("min_length").asInt(-1);
                    int max = var ? FlowEngine.INPUT_VAR_MAX : FlowEngine.INPUT_MAX.get(saveTo);
                    if (!c.path("min_length").isInt() || min < 1 || min > max) {
                        out.add(new Issue(ERROR, key, "bad_min_length", "The minimum length is 1 to " + max + " characters"));
                    }
                }
            }
            case "ai_reply" -> {
                // Whether the AI agent is set up is FlowService's to check (ai_not_configured)
                int turns = c.path("maxTurns").asInt(-1);
                if (c.has("maxTurns") && (!c.path("maxTurns").isInt() || turns < 1 || turns > FlowEngine.AI_TURNS_MAX)) {
                    out.add(new Issue(ERROR, key, "bad_max_turns", "The AI agent answers 1 to " + FlowEngine.AI_TURNS_MAX + " messages"));
                }
                if (c.path("instructions").asText("").length() > AI_INSTRUCTIONS_MAX) {
                    out.add(new Issue(ERROR, key, "instructions_too_long", "The instructions are longer than " + AI_INSTRUCTIONS_MAX + " characters"));
                }
            }
            case "set_field" -> {
                if (!FIELDS.contains(c.path("field").asText(""))) {
                    out.add(new Issue(ERROR, key, "bad_field", "The field to set is unknown"));
                }
            }
            default -> {
                // start, route and end have nothing else to check
            }
        }
    }

    private static void checkButtons(String key, JsonNode buttons, List<Issue> out) {
        int count = buttons.size();
        if (count < 1 || count > MAX_BUTTONS) {
            out.add(new Issue(ERROR, key, "button_count", "A message takes 1 to 3 buttons"));
        }
        Set<String> ids = new HashSet<>();
        for (JsonNode b : buttons) {
            String id = b.path("reply_id").asText("");
            if (id.isBlank()) {
                out.add(new Issue(ERROR, key, "bad_reply_id", "Each button needs a reply id"));
            } else if (!ids.add(id)) {
                out.add(new Issue(ERROR, key, "bad_reply_id", "Two buttons have the same reply id"));
            }
            checkTitle(key, b.get("title"), FlowEngine.BUTTON_TITLE_MAX, "button_title", out);
        }
    }

    private static void checkRows(String key, JsonNode rows, List<Issue> out) {
        if (rows.size() > FlowEngine.MAX_LIST_ROWS) {
            out.add(new Issue(ERROR, key, "too_many_rows", "A list takes 10 rows at most"));
        }
        if (rows.isEmpty()) {
            out.add(new Issue(WARNING, key, "no_rows", "The list has no rows, so the flow moves on"));
        }
        Set<String> ids = new HashSet<>();
        for (JsonNode r : rows) {
            String id = r.path("reply_id").asText("");
            if (id.isBlank() || !ids.add(id)) {
                out.add(new Issue(ERROR, key, "bad_reply_id", "Each list row needs its own reply id"));
            }
            checkTitle(key, r.get("title"), FlowEngine.ROW_TITLE_MAX, "row_title", out);
        }
    }

    /** A title: it is required and must fit */
    private static void checkTitle(String key, JsonNode title, int max, String prefix, List<Issue> out) {
        String en = en(title);
        if (en.isBlank()) {
            out.add(new Issue(ERROR, key, prefix + "_missing", "A button or row has no title"));
        } else if (en.codePointCount(0, en.length()) > max) {
            out.add(new Issue(ERROR, key, prefix + "_long", "A title is longer than " + max + " characters"));
        }
    }

    private static void checkText(String key, JsonNode text, String code, String message, List<Issue> out) {
        if (en(text).isBlank()) {
            out.add(new Issue(ERROR, key, code, message));
        }
    }

    /** Loops that have no waiting step, and paths that run more steps in one go than the engine allows */
    private static void checkLoopsAndChains(Node entry, Map<String, Node> byKey, List<Issue> out) {
        // A cycle among the steps that do not wait would run forever
        Map<String, Integer> colour = new HashMap<>();
        boolean loop = false;
        for (Node n : byKey.values()) {
            if (!WAITING.contains(n.type()) && colour.getOrDefault(n.key(), 0) == 0) {
                loop |= findLoop(n.key(), byKey, colour, out);
            }
        }
        if (loop) {
            return;
        }
        Map<String, Integer> steps = new HashMap<>();
        int longest = chain(entry.key(), byKey, steps, new HashSet<>());
        if (longest > FlowEngine.MAX_STEPS) {
            out.add(new Issue(ERROR, entry.key(), "chain_too_long",
                    "The steps run more than " + FlowEngine.MAX_STEPS + " in one reply; add a question in between"));
        }
    }

    private static boolean findLoop(String key, Map<String, Node> byKey, Map<String, Integer> colour, List<Issue> out) {
        colour.put(key, 1);
        for (String target : outgoing(byKey.get(key))) {
            if (target == null || !byKey.containsKey(target) || WAITING.contains(byKey.get(target).type())) {
                continue;
            }
            int state = colour.getOrDefault(target, 0);
            if (state == 1) {
                out.add(new Issue(ERROR, key, "loop_without_wait", "A loop has no question the customer answers"));
                return true;
            }
            if (state == 0 && findLoop(target, byKey, colour, out)) {
                return true;
            }
        }
        colour.put(key, 2);
        return false;
    }

    /** The most steps that run without a waiting step, counted from the given step; cycles were checked before */
    private static int chain(String key, Map<String, Node> byKey, Map<String, Integer> memo, Set<String> onPath) {
        Node n = byKey.get(key);
        if (n == null || WAITING.contains(n.type())) {
            return 0;
        }
        if (memo.containsKey(key)) {
            return memo.get(key);
        }
        if (!onPath.add(key)) {
            return 0;
        }
        int best = 0;
        for (String target : outgoing(n)) {
            if (target != null) {
                best = Math.max(best, chain(target, byKey, memo, onPath));
            }
        }
        onPath.remove(key);
        memo.put(key, best + 1);
        return best + 1;
    }

    static String ref(JsonNode c, String field) {
        return c.hasNonNull(field) ? c.get(field).asText() : null;
    }

    /** The text as the engine sends it: a plain string; an old {"en": …, "hi": …} gives its English, else its Hindi */
    static String en(JsonNode v) {
        if (v == null || v.isNull() || v.isMissingNode()) {
            return "";
        }
        if (v.isTextual()) {
            return v.asText().trim();
        }
        String en = v.path("en").asText("").trim();
        return en.isEmpty() ? v.path("hi").asText("").trim() : en;
    }
}
