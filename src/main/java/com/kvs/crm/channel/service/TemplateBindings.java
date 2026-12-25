package com.kvs.crm.channel.service;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Which approved WhatsApp template each system message uses, for the tenant in context (docs/plans/18-second-tenant.md, B4).
 * A tenant names its templates in its own WhatsApp account, so the name is the tenant's: it is a row of the tenant's
 * template_binding table, set by an admin in Settings. The booking messages have no default name: with no row they
 * go out only as plain text inside the 24-hour window. The others use crm.password-recovery.template or the built-in name.
 */
@Service
public class TemplateBindings {

    /** The system messages that name a template. The enum name is what the table and the API call it. */
    public enum Purpose {
        BOOKING_CONFIRMATION, BOOKING_RESCHEDULED, BOOKING_REMINDER, BOOKING_CANCELLED,
        PASSWORD_RECOVERY,
        /** The older Hindi call-consent template (हाँ / नहीं), used when no call-permission template is approved */
        CALL_CONSENT_HI,
        MISSED_CALL_CALLBACK
    }

    /**
     * One row of the Settings card. status says what the template list knows about the bound name on the WhatsApp account of
     * the tenant's default number: APPROVED, a Meta review state, or NOT_FOUND (no template of that name there). NOT_SET when no name is
     * chosen and the message has no default; name is null then.
     */
    public record Binding(String purpose, String defaultName, String name, boolean custom, String status) {
    }

    static final String AREA = "channel.template_binding";
    private static final Pattern NAME = Pattern.compile("^[a-z0-9_]{1,512}$");

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    /** The booking messages have none: the tenant chooses their templates */
    private final Map<Purpose, String> defaults = new EnumMap<>(Purpose.class);

    public TemplateBindings(JdbcTemplate jdbc, LeadAccess access,
                            @Value("${crm.password-recovery.template:verify_password_recovery}") String recovery) {
        this.jdbc = jdbc;
        this.access = access;
        defaults.put(Purpose.PASSWORD_RECOVERY, recovery);
        defaults.put(Purpose.CALL_CONSENT_HI, "call_consent_hi");
        defaults.put(Purpose.MISSED_CALL_CALLBACK, "missed_call_callback");
    }

    /** The template name for this message: the tenant's own binding, else the default, else null. Must run in the tenant's context. */
    public String name(Purpose purpose) {
        List<String> bound = jdbc.queryForList("SELECT template_name FROM template_binding WHERE purpose = ?", String.class, purpose.name());
        return bound.isEmpty() ? defaults.get(purpose) : bound.get(0);
    }

    /** What the Settings card shows, one row per purpose. Managers and admins. */
    public List<Binding> list(UserRef caller) {
        access.requireManager(caller);
        List<Binding> out = new ArrayList<>();
        for (Purpose purpose : Purpose.values()) {
            String name = name(purpose);
            out.add(new Binding(purpose.name(), defaults.get(purpose), name, custom(purpose, name), status(name)));
        }
        return out;
    }

    /**
     * Binds a template name to a purpose. A blank name, or the default name, removes the tenant's row, so the purpose
     * follows the default again. Admins only. The name is not required to exist yet (templates are synced from Meta); the
     * card shows whether it does.
     */
    public Binding save(UserRef caller, String purposeName, String templateName) {
        access.requireAdmin(caller);
        Purpose purpose = parse(purposeName);
        String name = templateName == null ? "" : templateName.trim();
        if (!name.isEmpty() && !NAME.matcher(name).matches()) {
            throw ApiException.badRequest("template_name_invalid",
                    "A template name uses lower-case letters, digits and underscores only, as it is written in WhatsApp Manager.");
        }
        boolean reset = name.isEmpty() || name.equals(defaults.get(purpose));
        if (reset) {
            jdbc.update("DELETE FROM template_binding WHERE purpose = ?", purpose.name());
        } else {
            jdbc.update("INSERT INTO template_binding (purpose, template_name, updated_by, updated_at) VALUES (?, ?, ?, now()) "
                    + "ON CONFLICT (purpose) DO UPDATE SET template_name = EXCLUDED.template_name, updated_by = EXCLUDED.updated_by, "
                    + "updated_at = EXCLUDED.updated_at", purpose.name(), name, caller.id());
        }
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, ?, ?::text[], 'ok', ?)",
                AREA, reset ? "reset" : "saved", "{" + purpose.name() + "}", caller.id());
        String now = name(purpose);
        return new Binding(purpose.name(), defaults.get(purpose), now, custom(purpose, now), status(now));
    }

    private boolean custom(Purpose purpose, String name) {
        return name != null && !name.equals(defaults.get(purpose));
    }

    private static Purpose parse(String purposeName) {
        try {
            return Purpose.valueOf(purposeName == null ? "" : purposeName.trim());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("unknown_purpose", "Unknown message: " + purposeName);
        }
    }

    /**
     * Templates belong to one WhatsApp Business Account, so only the default number's account counts (the one new templates are
     * made on). The list may still hold templates of an account connected before; those can't be sent from this number.
     */
    private String status(String name) {
        if (name == null) {
            return "NOT_SET";
        }
        List<String> states = jdbc.queryForList("SELECT status FROM whatsapp_template WHERE name = ? AND waba_id = "
                + "(SELECT waba_id FROM whatsapp_config ORDER BY is_default DESC, phone_number_id LIMIT 1)", String.class, name);
        if (states.isEmpty()) {
            return "NOT_FOUND";
        }
        return states.contains("APPROVED") ? "APPROVED" : states.get(0);
    }
}
