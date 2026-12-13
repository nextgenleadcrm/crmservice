package com.kvs.crm.channel.service;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Template variables (docs/plans/27-template-variables.md): the values an admin sets for {{n}} in Settings → Variables.
 * Three kinds of setting, all in the tenant table {@code template_variable}:
 * <ul>
 * <li>the fallback text of a lead or branch source, used when the lead has no value for it;</li>
 * <li>the business name, when the tenant wants another name in messages than the one in its registry row;</li>
 * <li>custom values the admin names, such as a website or an emergency line, sourced as {@code CUSTOM:<key>}.</li>
 * </ul>
 * The branch address and phone are not set here: they are saved on the branch (Settings → Branches).
 */
@Service
public class TemplateVariableService {

    /** The prefix of a custom value's source, e.g. {@code CUSTOM:website} */
    public static final String CUSTOM_PREFIX = "CUSTOM:";
    /** The prefix of a fallback text in the values map that {@link TemplateService#fill} reads, e.g. {@code FALLBACK:DOCTOR} */
    public static final String FALLBACK_PREFIX = "FALLBACK:";
    static final Pattern CUSTOM = Pattern.compile("^CUSTOM:[a-z0-9_]{1,40}$");
    static final int MAX_CUSTOM = 30;
    static final int MAX_VALUE = 200;
    static final int MAX_FALLBACK = 60;
    static final int MAX_LABEL = 60;

    /** The lead and branch sources, in the order the page shows them */
    static final List<String> FIXED = List.of("CUSTOMER_FIRST_NAME", "PRODUCT", "DOCTOR", "APPOINTMENT_DATETIME", "APPOINTMENT_REF",
            "REP_FIRST_NAME", "BUSINESS_NAME", "BRANCH_ADDRESS", "BRANCH_PHONE");

    /**
     * One row of the page. {@code value} is the admin's own value (custom values and the business name only). {@code fallback}
     * is the admin's text for an empty value, or null. {@code defaultFallback} is the built-in text. {@code usedIn} counts the
     * templates that use the variable.
     */
    public record Setting(String source, String label, String value, String fallback, String defaultFallback, int usedIn, boolean custom) {
    }

    public record CreateBody(String label, String value, String fallback) {
    }

    public record UpdateBody(String value, String fallback) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;

    public TemplateVariableService(JdbcTemplate jdbc, LeadAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    /** Whether a source is one a template can use: a lead or branch source, or a custom value of the right shape */
    static boolean isSource(String source) {
        return source != null && (TemplateService.SOURCES.contains(source) || CUSTOM.matcher(source).matches());
    }

    /** The page's rows: the fixed sources first, then the custom values by label. Managers and admins can read them. */
    public List<Setting> list(UserRef caller) {
        access.requireManager(caller);
        return rows();
    }

    private List<Setting> rows() {
        Map<String, Integer> used = usage();
        Map<String, Map<String, Object>> rows = new HashMap<>();
        List<Map<String, Object>> custom = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT source, label, value, fallback FROM template_variable ORDER BY label NULLS FIRST")) {
            rows.put((String) row.get("source"), row);
            if (((String) row.get("source")).startsWith(CUSTOM_PREFIX)) {
                custom.add(row);
            }
        }
        List<Setting> out = new ArrayList<>();
        for (String source : FIXED) {
            Map<String, Object> row = rows.get(source);
            out.add(new Setting(source, null, text(row, "value"), text(row, "fallback"),
                    TemplateService.fallback(source), used.getOrDefault(source, 0), false));
        }
        for (Map<String, Object> row : custom) {
            String source = (String) row.get("source");
            out.add(new Setting(source, (String) row.get("label"), text(row, "value"), text(row, "fallback"), null,
                    used.getOrDefault(source, 0), true));
        }
        return out;
    }

    /** Sets the fallback text of a source, or the value of the business name or of a custom value. Admins only. */
    public Setting update(UserRef caller, String source, UpdateBody body) {
        access.requireAdmin(caller);
        String fallback = trimmed(body == null ? null : body.fallback(), MAX_FALLBACK, "fallback_too_long",
                "A fallback text is up to 60 characters");
        if (source.startsWith(CUSTOM_PREFIX)) {
            requireCustom(source);
            String value = requiredValue(body == null ? null : body.value());
            jdbc.update("UPDATE template_variable SET value = ?, fallback = ?, updated_at = now() WHERE source = ?", value, fallback, source);
        } else if ("BUSINESS_NAME".equals(source)) {
            String value = trimmed(body == null ? null : body.value(), MAX_VALUE, "value_too_long",
                    "A business name is up to 200 characters");
            upsert(source, value, fallback);
        } else if (FIXED.contains(source)) {
            // Branch address and phone come from the branch: only their fallback is set here
            upsert(source, null, fallback);
        } else {
            throw ApiException.notFound();
        }
        return find(source);
    }

    /** Adds a custom value. Its source is made from the label: {@code CUSTOM:<key>}. Admins only. */
    public Setting create(UserRef caller, CreateBody body) {
        access.requireAdmin(caller);
        String label = body == null ? null : body.label() == null ? null : body.label().trim();
        if (label == null || label.isEmpty() || label.length() > MAX_LABEL) {
            throw ApiException.badRequest("label_required", "Give the value a name of up to 60 characters");
        }
        String value = requiredValue(body.value());
        String fallback = trimmed(body.fallback(), MAX_FALLBACK, "fallback_too_long", "A fallback text is up to 60 characters");
        Integer count = jdbc.queryForObject("SELECT count(*) FROM template_variable WHERE source LIKE 'CUSTOM:%'", Integer.class);
        if (count != null && count >= MAX_CUSTOM) {
            throw ApiException.badRequest("too_many_values", "You can have up to 30 values of your own");
        }
        String source = CUSTOM_PREFIX + uniqueKey(label);
        jdbc.update("INSERT INTO template_variable (source, label, value, fallback) VALUES (?, ?, ?, ?)", source, label, value, fallback);
        return find(source);
    }

    /** Removes a custom value. Refused while a template uses it: the message lists those templates. Admins only. */
    public void delete(UserRef caller, String source) {
        access.requireAdmin(caller);
        requireCustom(source);
        List<String> names = templatesUsing(source);
        if (!names.isEmpty()) {
            throw ApiException.conflict("variable_in_use", "Used by " + String.join(", ", names)
                    + ". Remove it from those templates first.");
        }
        jdbc.update("DELETE FROM template_variable WHERE source = ?", source);
    }

    /**
     * The values a send path adds to its sources, read from the tenant's settings: the business name override, every custom
     * value, and the fallback text of each source. A blank setting is left out, so the built-in text fills instead.
     */
    public static Map<String, String> sendValues(JdbcTemplate jdbc) {
        Map<String, String> out = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT source, value, fallback FROM template_variable")) {
            String source = (String) row.get("source");
            String value = (String) row.get("value");
            String fallback = (String) row.get("fallback");
            if ((source.startsWith(CUSTOM_PREFIX) || "BUSINESS_NAME".equals(source)) && value != null && !value.isBlank()) {
                out.put(source, value.trim());
            }
            if (fallback != null && !fallback.isBlank()) {
                out.put(FALLBACK_PREFIX + source, fallback.trim());
            }
        }
        return out;
    }

    /** The names of the templates whose variables use this source, in name order */
    List<String> templatesUsing(String source) {
        String json = "[{\"source\":\"" + source + "\"}]";
        return jdbc.queryForList("SELECT name FROM whatsapp_template WHERE variables @> CAST(? AS jsonb) ORDER BY name", String.class, json);
    }

    private Map<String, Integer> usage() {
        Map<String, Integer> out = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT v->>'source' AS source, count(DISTINCT t.id) AS n FROM whatsapp_template t, jsonb_array_elements(t.variables) v GROUP BY 1")) {
            if (row.get("source") != null) {
                out.put((String) row.get("source"), ((Number) row.get("n")).intValue());
            }
        }
        return out;
    }

    private Setting find(String source) {
        return rows().stream().filter(s -> s.source().equals(source)).findFirst().orElseThrow();
    }

    private void upsert(String source, String value, String fallback) {
        jdbc.update("INSERT INTO template_variable (source, value, fallback, updated_at) VALUES (?, ?, ?, now()) "
                + "ON CONFLICT (source) DO UPDATE SET value = EXCLUDED.value, fallback = EXCLUDED.fallback, updated_at = now()",
                source, value, fallback);
    }

    private void requireCustom(String source) {
        if (!CUSTOM.matcher(source).matches()) {
            throw ApiException.badRequest("not_custom", "Only a value of your own can be changed or removed here");
        }
        Integer found = jdbc.queryForObject("SELECT count(*) FROM template_variable WHERE source = ?", Integer.class, source);
        if (found == null || found == 0) {
            throw ApiException.notFound();
        }
    }

    private String uniqueKey(String label) {
        String base = label.toLowerCase().replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
        if (base.isEmpty()) {
            base = "value";
        }
        base = base.length() > 40 ? base.substring(0, 40) : base;
        String key = base;
        for (int n = 2; exists(CUSTOM_PREFIX + key); n++) {
            String suffix = "_" + n;
            key = (base.length() + suffix.length() > 40 ? base.substring(0, 40 - suffix.length()) : base) + suffix;
        }
        return key;
    }

    private boolean exists(String source) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM template_variable WHERE source = ?", Integer.class, source);
        return n != null && n > 0;
    }

    private String requiredValue(String raw) {
        String value = trimmed(raw, MAX_VALUE, "value_too_long", "A value is up to 200 characters");
        if (value == null) {
            throw ApiException.badRequest("value_required", "Enter the value");
        }
        return value;
    }

    /** The trimmed text, or null when blank. Refused when longer than the limit. */
    static String trimmed(String raw, int max, String code, String message) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        if (value.length() > max) {
            throw ApiException.badRequest(code, message);
        }
        return value;
    }

    private static String text(Map<String, Object> row, String column) {
        return row == null || row.get(column) == null ? null : (String) row.get(column);
    }
}
