package com.kvs.crm.automation.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.Locale;

/**
 * The flow engine's decisions that need no database (plan 16): which text a customer reads, what happens to a reply
 * that matches no option, and how a condition compares. Kept apart so they are unit-tested on their own.
 */
public final class FlowLogic {

    private FlowLogic() {
    }

    /** What to do with a reply that matches none of the options of the step the customer is on */
    public enum Fallback { REPROMPT, ROUTE, END, IGNORE }

    /**
     * A flow's fallback policy. onUnknownReply: REPROMPT (ask again up to maxReprompts times, then onExhaust), ROUTE,
     * END or IGNORE. timeoutMinutes: how long a waiting step waits before the lead is routed.
     */
    public record Policy(String onUnknownReply, int maxReprompts, int timeoutMinutes, String onExhaust) {

        public static final Policy DEFAULT = new Policy("REPROMPT", 2, 2, "ROUTE");

        /** Reads the stored JSON, filling anything missing or wrong with the defaults, so an odd row never stops a run */
        public static Policy of(JsonNode node) {
            if (node == null || !node.isObject()) {
                return DEFAULT;
            }
            String unknown = upper(node.path("onUnknownReply").asText(""));
            String exhaust = upper(node.path("onExhaust").asText(""));
            int reprompts = node.path("maxReprompts").isInt() ? node.path("maxReprompts").asInt() : DEFAULT.maxReprompts();
            int timeout = node.path("timeoutMinutes").isInt() ? node.path("timeoutMinutes").asInt() : DEFAULT.timeoutMinutes();
            return new Policy(
                    switch (unknown) {
                        case "REPROMPT", "ROUTE", "END", "IGNORE" -> unknown;
                        default -> DEFAULT.onUnknownReply();
                    },
                    Math.max(0, Math.min(reprompts, 5)),
                    Math.max(1, Math.min(timeout, 24 * 60)),
                    "END".equals(exhaust) ? "END" : "ROUTE");
        }
    }

    /** The action for a reply that matched nothing, given how many times this step was already asked again */
    public static Fallback decide(Policy policy, int repromptsSoFar) {
        return switch (policy.onUnknownReply()) {
            case "IGNORE" -> Fallback.IGNORE;
            case "ROUTE" -> Fallback.ROUTE;
            case "END" -> Fallback.END;
            default -> repromptsSoFar < policy.maxReprompts() ? Fallback.REPROMPT
                    : "END".equals(policy.onExhaust()) ? Fallback.END : Fallback.ROUTE;
        };
    }

    /**
     * The text of a step: one text, sent to every customer. A text is a plain string. Flows saved before the editor
     * kept one text stored {"en": …, "hi": …}; for those the English is sent, or the Hindi when there is no English.
     */
    public static String text(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return "";
        }
        if (value.isTextual()) {
            return value.asText();
        }
        String en = value.path("en").asText("");
        return en.isBlank() ? value.path("hi").asText("") : en;
    }

    /** Compares a value for a condition step: equals, not_equals, present, absent, gte (numbers) */
    public static boolean compare(String operator, String actual, String expected) {
        String op = operator == null ? "equals" : operator.toLowerCase(Locale.ROOT);
        return switch (op) {
            case "present" -> actual != null && !actual.isBlank();
            case "absent" -> actual == null || actual.isBlank();
            case "not_equals" -> !same(actual, expected);
            case "gte" -> number(actual).compareTo(number(expected)) >= 0;
            default -> same(actual, expected);
        };
    }

    /** Shortens a label to Meta's limit (20 for a button, 24 for a list row) */
    /** The text of a link-preview message: the body, then the URL on its own line unless the body already holds it (plan 24) */
    public static String withUrl(String body, String url) {
        String b = body == null ? "" : body.strip();
        if (url == null || url.isBlank() || b.contains(url)) {
            return b;
        }
        return b.isEmpty() ? url : b + "\n" + url;
    }

    /** A link a send_link step may open: https, a host with a dot, no spaces, at most 2000 characters (plan 24) */
    public static boolean linkOk(String url) {
        if (url == null || url.length() > LINK_MAX || url.chars().anyMatch(Character::isWhitespace)) {
            return false;
        }
        try {
            java.net.URI u = new java.net.URI(url);
            return "https".equalsIgnoreCase(u.getScheme()) && u.getHost() != null && u.getHost().contains(".");
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    public static final int LINK_MAX = 2000;

    /** The id a send_image step names, or null when it is not a uuid */
    public static java.util.UUID uuidOrNull(String s) {
        try {
            return s == null || s.isBlank() ? null : java.util.UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static boolean same(String a, String b) {
        return (a == null ? "" : a.trim()).equalsIgnoreCase(b == null ? "" : b.trim());
    }

    private static BigDecimal number(String s) {
        try {
            return new BigDecimal(s == null ? "0" : s.trim());
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    private static String upper(String s) {
        return s == null ? "" : s.toUpperCase(Locale.ROOT);
    }

    /** A template button's text as a TEMPLATE_REPLY trigger compares it: trimmed, NFC, lower case. Null is empty. */
    public static String tapText(String text) {
        return text == null ? "" : java.text.Normalizer.normalize(text.trim(), java.text.Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    /** The button texts a TEMPLATE_REPLY flow starts on (trigger_config.buttons), as tapText compares them */
    public static java.util.Set<String> tapButtons(JsonNode config) {
        java.util.Set<String> out = new java.util.HashSet<>();
        JsonNode list = config == null ? null : config.path("buttons");
        if (list != null && list.isArray()) {
            for (JsonNode b : list) {
                String t = tapText(b.asText(""));
                if (!t.isEmpty()) {
                    out.add(t);
                }
            }
        }
        return out;
    }
}
