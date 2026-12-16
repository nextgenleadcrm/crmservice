package com.kvs.crm.booking.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.booking.service.BookingNotifier.Use;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The booking messages sent as plain text inside the customer's 24-hour window, in the tenant's own words (Settings,
 * WhatsApp, Templates). Outside the window only the approved template may be sent, so these are not used there. A
 * message with no row in window_message uses the built-in wording. Placeholders in braces are filled per appointment.
 */
@Service
public class WindowMessages {

    /** The placeholders a message may use, and the template source each one is filled from */
    public static final Map<String, String> PLACEHOLDERS = new LinkedHashMap<>();
    static {
        PLACEHOLDERS.put("name", "CUSTOMER_FIRST_NAME");
        PLACEHOLDERS.put("doctor", "DOCTOR");
        PLACEHOLDERS.put("business", "BUSINESS_NAME");
        PLACEHOLDERS.put("when", "APPOINTMENT_DATETIME");
        PLACEHOLDERS.put("ref", "APPOINTMENT_REF");
    }

    private static final Map<Use, String> DEFAULTS = new EnumMap<>(Use.class);
    static {
        DEFAULTS.put(Use.CONFIRMATION, "Hi {name}, your appointment with {doctor} at {business} is booked for {when}. Ref {ref}.");
        DEFAULTS.put(Use.RESCHEDULED, "Hi {name}, your appointment with {doctor} at {business} has been moved to {when}. Ref {ref}.");
        DEFAULTS.put(Use.REMINDER, "Hi {name}, a reminder of your appointment with {doctor} at {business} on {when}. Ref {ref}.");
        DEFAULTS.put(Use.CANCELLED, "Hi {name}, your appointment with {doctor} at {business} on {when} has been cancelled. "
                + "Reply here if you would like a new time.");
    }

    private static final Pattern TOKEN = Pattern.compile("\\{([^{}]*)}");
    static final int MAX_LENGTH = 1024;
    static final String AREA = "booking.window_message";

    /** One message as the Settings card shows it */
    public record Message(String purpose, String body, String defaultBody, boolean custom, Instant updatedAt) {
    }

    /** The card's data: the messages and the sample values its preview fills them with */
    public record Listing(List<Message> messages, Map<String, String> samples, List<String> placeholders) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;

    public WindowMessages(JdbcTemplate jdbc, LeadAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    /** The message for this use, filled with the appointment's values. Runs in the tenant's context. */
    public String text(Use use, Map<String, String> sources) {
        return fill(body(use), sources);
    }

    static String fill(String body, Map<String, String> sources) {
        Matcher m = TOKEN.matcher(body);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String source = PLACEHOLDERS.get(m.group(1).trim());
            String value = source == null ? m.group() : sources.getOrDefault(source, "");
            m.appendReplacement(out, Matcher.quoteReplacement(value == null ? "" : value));
        }
        m.appendTail(out);
        return out.toString().replaceAll(" +", " ").replace(" .", ".").replace(" ,", ",").trim();
    }

    private String body(Use use) {
        List<String> saved = jdbc.queryForList("SELECT body FROM window_message WHERE purpose = ?", String.class, use.name());
        return saved.isEmpty() ? DEFAULTS.get(use) : saved.get(0);
    }

    /** Every message, for the Settings card. Managers and admins. */
    public Listing list(UserRef caller) {
        access.requireManager(caller);
        List<Message> out = new ArrayList<>();
        for (Use use : Use.values()) {
            List<Map<String, Object>> row = jdbc.queryForList("SELECT body, updated_at FROM window_message WHERE purpose = ?", use.name());
            out.add(row.isEmpty()
                    ? new Message(use.name(), DEFAULTS.get(use), DEFAULTS.get(use), false, null)
                    : new Message(use.name(), (String) row.get(0).get("body"), DEFAULTS.get(use), true,
                            ((java.sql.Timestamp) row.get(0).get("updated_at")).toInstant()));
        }
        return new Listing(out, samples(), List.copyOf(PLACEHOLDERS.keySet()));
    }

    /**
     * Saves the tenant's wording. A blank body, or the built-in wording, removes the row, so the message follows the
     * default again. Admins only. Only the known placeholders are allowed, so a typo never reaches a customer.
     */
    public Message save(UserRef caller, String purposeName, String body) {
        access.requireAdmin(caller);
        Use use = parse(purposeName);
        String text = body == null ? "" : body.strip();
        if (text.length() > MAX_LENGTH) {
            throw ApiException.badRequest("message_too_long", "A message can be at most " + MAX_LENGTH + " characters.");
        }
        Matcher m = TOKEN.matcher(text);
        while (m.find()) {
            if (!PLACEHOLDERS.containsKey(m.group(1).trim())) {
                throw ApiException.badRequest("placeholder_unknown", "Unknown placeholder " + m.group()
                        + ". Use {name}, {doctor}, {business}, {when} or {ref}.");
            }
        }
        boolean reset = text.isEmpty() || text.equals(DEFAULTS.get(use));
        if (reset) {
            jdbc.update("DELETE FROM window_message WHERE purpose = ?", use.name());
        } else {
            jdbc.update("INSERT INTO window_message (purpose, body, updated_by, updated_at) VALUES (?, ?, ?, now()) "
                    + "ON CONFLICT (purpose) DO UPDATE SET body = EXCLUDED.body, updated_by = EXCLUDED.updated_by, "
                    + "updated_at = EXCLUDED.updated_at", use.name(), text, caller.id());
        }
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, ?, ?::text[], 'ok', ?)",
                AREA, reset ? "reset" : "saved", "{" + use.name() + "}", caller.id());
        return list(caller).messages().stream().filter(x -> x.purpose().equals(use.name())).findFirst().orElseThrow();
    }

    /** Example values for the preview: the business's own name, the rest made up */
    private Map<String, String> samples() {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("name", "Asha");
        out.put("doctor", "Dr Mehta");
        String tenant = TenantContext.current().orElse(null);
        List<String> names = tenant == null ? List.of()
                : jdbc.queryForList("SELECT display_name FROM common.tenant_schemas WHERE tenant_id = ?", String.class, tenant);
        out.put("business", names.isEmpty() || names.get(0) == null ? "" : names.get(0));
        out.put("when", TemplateService.appointmentDateTime(LocalDateTime.of(2026, 12, 5, 10, 30)
                .atZone(ZoneId.of("Asia/Kolkata")).toInstant()));
        out.put("ref", TemplateService.appointmentRef(UUID.fromString("3f9a1c2b-0000-4000-8000-000000000000")));
        return out;
    }

    private static Use parse(String purposeName) {
        try {
            return Use.valueOf(purposeName == null ? "" : purposeName.trim());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("purpose_unknown", "Unknown message: " + purposeName);
        }
    }
}
