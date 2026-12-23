package com.kvs.crm.booking.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.booking.service.BookingNotifier.Use;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The booking messages sent as plain text inside the customer's 24-hour window, in the tenant's own words (Settings,
 * WhatsApp, Templates). Outside the window only the approved template may be sent, so these are not used there. A
 * message has one wording per language, and a customer gets the one of their saved language (English when that is blank,
 * not one of the languages the admin chose, or not written yet). One with no row in window_message uses the built-in wording. Placeholders in braces are filled per appointment.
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

    /** The languages an admin can choose from, as contacts.language holds them. The web app's lib/languages.js has the same list. */
    public static final List<String> LANGUAGES = List.of("en", "hi", "ne", "mr", "gu", "bn", "pa", "ta", "te", "kn", "ml", "or", "ur");
    /** The languages of a tenant that has not chosen: the ones with built-in wording */
    static final List<String> DEFAULT_LANGUAGES = List.of("en", "hi", "ne");
    /** Always on: customers with no saved language, or one that is off or not written yet, get it */
    static final String FALLBACK = "en";

    private static final Map<String, Map<Use, String>> DEFAULTS = Map.of(
            "en", Map.of(
                    Use.CONFIRMATION, "Hi {name}, your appointment with {doctor} at {business} is booked for {when}. Ref {ref}.",
                    Use.RESCHEDULED, "Hi {name}, your appointment with {doctor} at {business} has been moved to {when}. Ref {ref}.",
                    Use.REMINDER, "Hi {name}, a reminder of your appointment with {doctor} at {business} on {when}. Ref {ref}.",
                    Use.CANCELLED, "Hi {name}, your appointment with {doctor} at {business} on {when} has been cancelled. "
                            + "Reply here if you would like a new time."),
            "hi", Map.of(
                    Use.CONFIRMATION, "नमस्ते {name}, {business} में {doctor} के साथ आपका अपॉइंटमेंट {when} के लिए बुक हो गया है। रेफ़: {ref}",
                    Use.RESCHEDULED, "नमस्ते {name}, {business} में {doctor} के साथ आपका अपॉइंटमेंट बदलकर {when} कर दिया गया है। रेफ़: {ref}",
                    Use.REMINDER, "नमस्ते {name}, याद दिला दें कि {business} में {doctor} के साथ आपका अपॉइंटमेंट {when} को है। रेफ़: {ref}",
                    Use.CANCELLED, "नमस्ते {name}, {business} में {doctor} के साथ {when} का आपका अपॉइंटमेंट रद्द कर दिया गया है। "
                            + "नया समय चाहिए तो यहीं जवाब दें।"),
            "ne", Map.of(
                    Use.CONFIRMATION, "नमस्ते {name}, {business} मा {doctor} सँग तपाईंको अपोइन्टमेन्ट {when} का लागि बुक भएको छ। रेफ: {ref}",
                    Use.RESCHEDULED, "नमस्ते {name}, {business} मा {doctor} सँग तपाईंको अपोइन्टमेन्ट सारेर {when} मा राखिएको छ। रेफ: {ref}",
                    Use.REMINDER, "नमस्ते {name}, {business} मा {doctor} सँग तपाईंको अपोइन्टमेन्ट {when} मा छ भनी सम्झाउन चाहन्छौं। रेफ: {ref}",
                    Use.CANCELLED, "नमस्ते {name}, {business} मा {doctor} सँग {when} को तपाईंको अपोइन्टमेन्ट रद्द गरिएको छ। "
                            + "नयाँ समय चाहिएमा यहीँ जवाफ दिनुहोस्।"));

    /** Month names as customers read them. Written out, so they do not depend on the locale data of the Java that runs. */
    private static final Map<String, List<String>> MONTHS = Map.of(
            "hi", List.of("जनवरी", "फ़रवरी", "मार्च", "अप्रैल", "मई", "जून", "जुलाई", "अगस्त", "सितंबर", "अक्टूबर", "नवंबर", "दिसंबर"),
            "ne", List.of("जनवरी", "फेब्रुअरी", "मार्च", "अप्रिल", "मे", "जुन", "जुलाई", "अगस्ट", "सेप्टेम्बर", "अक्टोबर", "नोभेम्बर", "डिसेम्बर"));
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH);

    private static final Pattern TOKEN = Pattern.compile("\\{([^{}]*)}");
    static final int MAX_LENGTH = 1024;
    static final String AREA = "booking.window_message";

    static final String SETTING = "window_message_languages";

    /**
     * One message as the Settings card shows it. In a language without built-in wording defaultBody is blank, and until the
     * tenant writes its own, written is false and body is the English message, which is what customers get.
     */
    public record Message(String purpose, String body, String defaultBody, boolean custom, boolean written, Instant updatedAt) {
    }

    /** The card's data in one language: the messages and the sample values its preview fills them with */
    public record Listing(List<Message> messages, Map<String, String> samples, List<String> placeholders) {
    }

    /** The languages the tenant writes its messages in, and all it can choose from */
    public record Languages(List<String> chosen, List<String> available) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;

    public WindowMessages(JdbcTemplate jdbc, LeadAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    /** The message for this use in this language, filled with the appointment's values. Runs in the tenant's context. */
    public String text(Use use, String language, Map<String, String> sources) {
        return fill(body(use, language), sources);
    }

    /** The language this message goes out in: the customer's saved one when the tenant uses it and it is written, else English */
    public String languageFor(Use use, UUID contactId) {
        List<String> saved = jdbc.queryForList("SELECT language FROM contacts WHERE id = ?", String.class, contactId);
        String language = saved.isEmpty() ? null : saved.get(0);
        return language != null && chosen().contains(language) && wording(use, language) != null ? language : FALLBACK;
    }

    /** The tenant's languages, in the order of LANGUAGES; English is always one of them */
    private List<String> chosen() {
        List<String> rows = jdbc.queryForList("SELECT value FROM tenant_setting WHERE name = ?", String.class, SETTING);
        if (rows.isEmpty()) {
            return DEFAULT_LANGUAGES;
        }
        List<String> saved = List.of(rows.get(0).split(","));
        return LANGUAGES.stream().filter(l -> l.equals(FALLBACK) || saved.contains(l)).toList();
    }

    /** Managers and admins */
    public Languages languages(UserRef caller) {
        access.requireManager(caller);
        return new Languages(chosen(), LANGUAGES);
    }

    /** Admins only. English stays on even when it is left out. The wording of a language that is taken off is kept for later. */
    @Transactional
    public Languages saveLanguages(UserRef caller, List<String> codes) {
        access.requireAdmin(caller);
        if (codes == null) {
            throw ApiException.badRequest("languages_required", "Send the languages to use.");
        }
        codes.forEach(WindowMessages::parseLanguage);
        String value = String.join(",", LANGUAGES.stream().filter(l -> l.equals(FALLBACK) || codes.contains(l)).toList());
        jdbc.update("INSERT INTO tenant_setting (name, value, updated_by, updated_at) VALUES (?, ?, ?, now()) "
                + "ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
                SETTING, value, caller.id());
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, 'languages', ?::text[], 'ok', ?)",
                AREA, "{" + value + "}", caller.id());
        return languages(caller);
    }

    /** The appointment's start in clinic time, with the month in the language: "5 Dec 2026, 10:30 AM", "5 दिसंबर 2026, 10:30 AM" */
    static String dateTime(Instant start, String language) {
        List<String> months = MONTHS.get(language);
        if (months == null) {
            return TemplateService.appointmentDateTime(start);
        }
        ZonedDateTime at = start.atZone(BusinessHours.ZONE);
        return at.getDayOfMonth() + " " + months.get(at.getMonthValue() - 1) + " " + at.getYear() + ", " + at.format(TIME);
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
        return out.toString().replaceAll(" +", " ").replace(" .", ".").replace(" ,", ",").replace(" ।", "।").trim();
    }

    /** The built-in wording, or null for a language that has none */
    private static String defaultBody(Use use, String language) {
        return DEFAULTS.getOrDefault(language, Map.of()).get(use);
    }

    private String body(Use use, String language) {
        String text = wording(use, language);
        return text == null ? wording(use, FALLBACK) : text;
    }

    /** The tenant's wording, else the built-in one, else null */
    private String wording(Use use, String language) {
        List<String> saved = jdbc.queryForList("SELECT body FROM window_message WHERE purpose = ? AND language = ?", String.class,
                use.name(), language);
        return saved.isEmpty() ? defaultBody(use, language) : saved.get(0);
    }

    /** Every message in one language (English when none is named), for the Settings card. Managers and admins. */
    public Listing list(UserRef caller, String languageCode) {
        access.requireManager(caller);
        String language = parseLanguage(languageCode);
        List<Message> out = new ArrayList<>();
        for (Use use : Use.values()) {
            List<Map<String, Object>> row = jdbc.queryForList("SELECT body, updated_at FROM window_message "
                    + "WHERE purpose = ? AND language = ?", use.name(), language);
            String builtIn = defaultBody(use, language);
            out.add(row.isEmpty()
                    ? new Message(use.name(), body(use, language), builtIn == null ? "" : builtIn, false, builtIn != null, null)
                    : new Message(use.name(), (String) row.get(0).get("body"), builtIn == null ? "" : builtIn, true, true,
                            ((java.sql.Timestamp) row.get(0).get("updated_at")).toInstant()));
        }
        return new Listing(out, samples(language), List.copyOf(PLACEHOLDERS.keySet()));
    }

    /**
     * Saves the tenant's wording in one language (English when none is named). A blank body, or the built-in
     * wording, removes the row, so the message follows the default again. Admins only. Only the known placeholders are allowed, so a typo never reaches a customer.
     */
    public Message save(UserRef caller, String purposeName, String languageCode, String body) {
        access.requireAdmin(caller);
        Use use = parse(purposeName);
        String language = parseLanguage(languageCode);
        if (!chosen().contains(language)) {
            throw ApiException.conflict("language_off", "This language is not in use any more. Reload the page.");
        }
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
        boolean reset = text.isEmpty() || text.equals(defaultBody(use, language));
        if (reset) {
            jdbc.update("DELETE FROM window_message WHERE purpose = ? AND language = ?", use.name(), language);
        } else {
            jdbc.update("INSERT INTO window_message (purpose, language, body, updated_by, updated_at) VALUES (?, ?, ?, ?, now()) "
                    + "ON CONFLICT (purpose, language) DO UPDATE SET body = EXCLUDED.body, updated_by = EXCLUDED.updated_by, "
                    + "updated_at = EXCLUDED.updated_at", use.name(), language, text, caller.id());
        }
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, ?, ?::text[], 'ok', ?)",
                AREA, reset ? "reset" : "saved", "{" + use.name() + "," + language + "}", caller.id());
        return list(caller, language).messages().stream().filter(x -> x.purpose().equals(use.name())).findFirst().orElseThrow();
    }

    /** Example values for the preview: the business's own name, the rest made up */
    private Map<String, String> samples(String language) {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("name", "Asha");
        out.put("doctor", "Dr Mehta");
        String tenant = TenantContext.current().orElse(null);
        List<String> names = tenant == null ? List.of()
                : jdbc.queryForList("SELECT display_name FROM common.tenant_schemas WHERE tenant_id = ?", String.class, tenant);
        out.put("business", names.isEmpty() || names.get(0) == null ? "" : names.get(0));
        out.put("when", dateTime(LocalDateTime.of(2026, 12, 5, 10, 30).atZone(BusinessHours.ZONE).toInstant(), language));
        out.put("ref", TemplateService.appointmentRef(UUID.fromString("3f9a1c2b-0000-4000-8000-000000000000")));
        return out;
    }

    private static String parseLanguage(String code) {
        String language = code == null || code.isBlank() ? FALLBACK : code.trim();
        if (!LANGUAGES.contains(language)) {
            throw ApiException.badRequest("language_unknown", "Unknown language: " + code + ". Use one of " + String.join(", ", LANGUAGES) + ".");
        }
        return language;
    }

    private static Use parse(String purposeName) {
        try {
            return Use.valueOf(purposeName == null ? "" : purposeName.trim());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("purpose_unknown", "Unknown message: " + purposeName);
        }
    }
}
