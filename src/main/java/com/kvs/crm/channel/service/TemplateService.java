package com.kvs.crm.channel.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * WhatsApp message templates (docs/plans/14-whatsapp-templates.md). Admins write and submit them; managers read them.
 * Meta approves them; the status comes back by webhook and by a sync. Only approved, enabled templates whose variables
 * are all set can be sent to a customer. Each variable is filled by the server from the lead, never typed by a rep.
 */
@Service
public class TemplateService {

    /** Where a variable's value comes from. FREE_TEXT is not offered (plan 14, decision 2). */
    public static final Set<String> SOURCES = Set.of("CUSTOMER_FIRST_NAME", "PRODUCT", "DOCTOR", "REP_FIRST_NAME", "BUSINESS_NAME",
            "APPOINTMENT_DATETIME", "APPOINTMENT_REF", "BRANCH_ADDRESS", "BRANCH_PHONE");

    /** The clinic's time zone: appointment times are shown in it (business hours are IST too) */
    static final ZoneId CLINIC_ZONE = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter APPOINTMENT_TIME = DateTimeFormatter.ofPattern("d MMM yyyy, h:mm a", Locale.ENGLISH);
    static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{(\\d+)}}");
    static final Pattern NAME = Pattern.compile("^[a-z0-9_]+$");
    static final Set<String> LANGUAGES = Set.of("en", "hi");

    /** A variable: {{index}} in the body, its source, and the example Meta needs to review it */
    public record Variable(int index, String source, String example) {
    }

    /** One template as the app shows it */
    public record Template(UUID id, String wabaId, String metaId, String name, String language, String category,
                           String headerText, String body, String footerText, List<Variable> variables, String status,
                           String rejectedReason, boolean enabled, Instant syncedAt, List<String> buttons,
                           boolean callPermission, String headerFormat, boolean hasImage, AuthOptions auth, UrlButton urlButton, PhoneButton phoneButton) {

        /** Without a phone button (the form most callers and tests build before the phone button) */
        public Template(UUID id, String wabaId, String metaId, String name, String language, String category, String headerText,
                        String body, String footerText, List<Variable> variables, String status, String rejectedReason,
                        boolean enabled, Instant syncedAt, List<String> buttons, boolean callPermission, String headerFormat,
                        boolean hasImage, AuthOptions auth, UrlButton urlButton) {
            this(id, wabaId, metaId, name, language, category, headerText, body, footerText, variables, status, rejectedReason,
                    enabled, syncedAt, buttons, callPermission, headerFormat, hasImage, auth, urlButton, null);
        }

        /** A Utility or Marketing template (no Authentication extras) */
        public Template(UUID id, String wabaId, String metaId, String name, String language, String category, String headerText,
                        String body, String footerText, List<Variable> variables, String status, String rejectedReason,
                        boolean enabled, Instant syncedAt, List<String> buttons, boolean callPermission, String headerFormat,
                        boolean hasImage) {
            this(id, wabaId, metaId, name, language, category, headerText, body, footerText, variables, status, rejectedReason,
                    enabled, syncedAt, buttons, callPermission, headerFormat, hasImage, null, null);
        }

        /** A template without an image header (the form most callers and tests build) */
        public Template(UUID id, String wabaId, String metaId, String name, String language, String category, String headerText,
                        String body, String footerText, List<Variable> variables, String status, String rejectedReason,
                        boolean enabled, Instant syncedAt, List<String> buttons, boolean callPermission) {
            this(id, wabaId, metaId, name, language, category, headerText, body, footerText, variables, status, rejectedReason,
                    enabled, syncedAt, buttons, callPermission, TEXT, false);
        }

        /** A picture or a video header: the file is kept in whatsapp_template_image and sent with the template */
        public boolean mediaHeader() {
            return IMAGE.equals(headerFormat) || VIDEO.equals(headerFormat);
        }

        /** A one-time code template (Meta's Authentication category): never sent to a lead from the app */
        public boolean authentication() {
            return AUTHENTICATION.equals(category);
        }

        /**
         * Every {{n}} in the body has a variable, and an image header has its picture, so the message can be sent. An
         * Authentication template's {{1}} is the code, filled when it is sent, so it is complete as it is.
         */
        public boolean complete() {
            return authentication() || variables.size() == placeholders(body).size() && (!mediaHeader() || hasImage);
        }
    }

    /**
     * The extras Meta lets an admin choose for an Authentication template (its wording is Meta's own): the security note,
     * the expiry line (1 to 90 minutes, or none), and the code button: COPY_CODE with its text, or ONE_TAP autofill with
     * the Android app's package name and signature hash (Meta shows Copy code when the app can't autofill).
     */
    public record AuthOptions(Boolean securityNote, Integer expiryMinutes, String otpType, String buttonText,
                              String packageName, String signatureHash) {
    }

    /** A link button: the text the customer taps and the https address it opens (a fixed address, no variable) */
    public record UrlButton(String text, String url) {
    }

    /** A phone button: the text the customer taps and the international number it dials. One kind of button per template. */
    public record PhoneButton(String text, String phone) {
    }

    /** Most characters in a link address (Meta's limit for a static URL) */
    static final int MAX_URL = 2000;

    /** Meta's category for one-time codes */
    public static final String AUTHENTICATION = "AUTHENTICATION";
    static final String COPY_CODE = "COPY_CODE";
    static final String ONE_TAP = "ONE_TAP";
    static final int MAX_EXPIRY_MINUTES = 90;
    /** SQL: not a one-time code template. Lead messages, flows and system messages never send one. */
    static final String NOT_AUTH = "category <> 'AUTHENTICATION' ";
    static final Pattern PACKAGE_NAME = Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$");
    static final Pattern SIGNATURE_HASH = Pattern.compile("^[A-Za-z0-9+/]{11}$");
    /** An international phone number: + and the country code, then 7 to 14 digits */
    static final Pattern PHONE = Pattern.compile("^\\+[1-9]\\d{7,14}$");

    /** Header formats: TEXT (header_text, or no header when it is empty) or IMAGE (a picture, plan 14) */
    public static final String TEXT = "TEXT";
    public static final String IMAGE = "IMAGE";
    /** A video header (MP4, up to 16 MB, plan 28): the same file store and send path as IMAGE */
    public static final String VIDEO = "VIDEO";

    /** What the editor saves */
    public record TemplateRequest(String name, String language, String headerText, String body, String footerText,
                                  List<Variable> variables, String category, List<String> buttons,
                                  Boolean callPermission, String headerFormat, AuthOptions auth, UrlButton urlButton,
                                  PhoneButton phoneButton) {

        public TemplateRequest(String name, String language, String headerText, String body, String footerText,
                               List<Variable> variables, String category, List<String> buttons, Boolean callPermission,
                               String headerFormat, AuthOptions auth, UrlButton urlButton) {
            this(name, language, headerText, body, footerText, variables, category, buttons, callPermission, headerFormat, auth,
                    urlButton, null);
        }

        public TemplateRequest(String name, String language, String headerText, String body, String footerText,
                               List<Variable> variables, String category, List<String> buttons, Boolean callPermission,
                               String headerFormat, AuthOptions auth) {
            this(name, language, headerText, body, footerText, variables, category, buttons, callPermission, headerFormat, auth, null);
        }

        public TemplateRequest(String name, String language, String headerText, String body, String footerText,
                               List<Variable> variables, String category, List<String> buttons, Boolean callPermission,
                               String headerFormat) {
            this(name, language, headerText, body, footerText, variables, category, buttons, callPermission, headerFormat, null, null);
        }

        public TemplateRequest(String name, String language, String headerText, String body, String footerText,
                               List<Variable> variables, String category, List<String> buttons, Boolean callPermission) {
            this(name, language, headerText, body, footerText, variables, category, buttons, callPermission, null, null);
        }

        /** The header the editor chose, normalised: IMAGE, VIDEO or TEXT */
        String headerKind() {
            String f = headerFormat == null ? "" : headerFormat.trim().toUpperCase();
            return IMAGE.equals(f) || VIDEO.equals(f) ? f : TEXT;
        }

        boolean mediaHeader() {
            return !TEXT.equals(headerKind());
        }
    }

    /** Most quick-reply buttons a template can have, and the most characters in one (Meta's limits) */
    static final int MAX_BUTTONS = 3;
    static final int MAX_BUTTON_TEXT = 25;

    /** The categories the app writes and keeps: Utility and Marketing for leads, Authentication for one-time codes */
    static final Set<String> CATEGORIES = Set.of("UTILITY", "MARKETING", "AUTHENTICATION");

    /** The sender for a WABA: any number of the account (its token is used) */
    record Sender(String phoneNumberId, String wabaId) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final MetaGraph graph;
    private final ChannelSettings settings;
    private final ObjectMapper json;
    private final Clock clock;
    private final TemplateImages images;

    @org.springframework.beans.factory.annotation.Autowired
    public TemplateService(JdbcTemplate jdbc, LeadAccess access, MetaGraph graph, ChannelSettings settings, ObjectMapper json,
                           Clock clock, TemplateImages images) {
        this.images = images;
        this.jdbc = jdbc;
        this.access = access;
        this.graph = graph;
        this.settings = settings;
        this.json = json;
        this.clock = clock;
    }

    /** Without the picture store: for tests of the pure helpers */
    public TemplateService(JdbcTemplate jdbc, LeadAccess access, MetaGraph graph, ChannelSettings settings, ObjectMapper json,
                           Clock clock) {
        this(jdbc, access, graph, settings, json, clock, null);
    }

    private static final String COLUMNS = "id, waba_id, meta_id, name, language, category, header_text, body, footer_text, "
            + "variables::text AS variables, status, rejected_reason, enabled, synced_at, buttons::text AS buttons, call_permission, "
            + "header_format, EXISTS (SELECT 1 FROM whatsapp_template_image i WHERE i.template_id = whatsapp_template.id) AS has_image, "
            + "auth_options::text AS auth_options, url_button::text AS url_button, phone_button::text AS phone_button";

    // ---- Reading ----

    /** Every template of the tenant, for the Templates page. Managers and admins. */
    public List<Template> list(UserRef caller) {
        access.requireManager(caller);
        return jdbc.query("SELECT " + COLUMNS + " FROM whatsapp_template ORDER BY status, name, language", (rs, i) -> read(rs));
    }

    /** A sendable template as a rep sees it on the Templates page: no Meta id, status or account */
    public record Available(UUID id, String name, String language, String category, String headerFormat, String headerText,
                            String body, String footerText, List<Variable> variables, List<String> buttons,
                            boolean callPermission, boolean hasImage, UrlButton urlButton, PhoneButton phoneButton) {
    }

    /**
     * Every template a rep can send now, on any of the tenant's WhatsApp accounts: approved, shown to reps and complete (the
     * same rule as the send pop-up). Read only; any signed-in user of the tenant.
     */
    public List<Available> available(UserRef caller) {
        if (caller == null) {
            throw ApiException.forbidden("forbidden", "Sign in first");
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM whatsapp_template WHERE status = 'APPROVED' AND enabled AND " + NOT_AUTH
                        + "AND waba_id IN (SELECT waba_id FROM whatsapp_config) ORDER BY name, language", (rs, i) -> read(rs)).stream()
                .filter(Template::complete)
                .map(t -> new Available(t.id(), t.name(), t.language(), t.category(), t.headerFormat(), t.headerText(), t.body(),
                        t.footerText(), t.variables(), t.buttons(), t.callPermission(), t.hasImage(), t.urlButton(), t.phoneButton()))
                .toList();
    }

    /** The approved, enabled templates of one WABA whose variables are complete: what the send pop-up offers */
    public List<Template> approvedFor(String wabaId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM whatsapp_template WHERE waba_id = ? AND status = 'APPROVED' AND enabled AND "
                + NOT_AUTH + "ORDER BY name, language", (rs, i) -> read(rs), wabaId).stream().filter(Template::complete).toList();
    }

    /** One approved, enabled template by id, or empty when it is not sendable */
    public Optional<Template> sendable(UUID id, String wabaId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM whatsapp_template WHERE id = ?", (rs, i) -> read(rs), id).stream()
                .filter(t -> t.wabaId().equals(wabaId) && "APPROVED".equals(t.status()) && t.enabled() && t.complete()
                        && !t.authentication())
                .findFirst();
    }

    /** The approved template with this name and language on a WABA (any enabled state), or empty. For a system message such as the call consent. */
    public Optional<Template> approvedNamed(String wabaId, String name, String language) {
        return jdbc.query("SELECT " + COLUMNS + " FROM whatsapp_template WHERE waba_id = ? AND name = ? AND language = ? AND status = 'APPROVED' AND "
                        + NOT_AUTH,
                (rs, i) -> read(rs), wabaId, name, language).stream().findFirst();
    }

    /**
     * An approved call-permission template (call_permission_request component) in this language without variables, or
     * empty. Ask to call sends it outside the 24-hour window: one message, one "Allow calls" tap.
     */
    public Optional<Template> approvedCallPermission(String wabaId, String language) {
        return jdbc.query("SELECT " + COLUMNS + " FROM whatsapp_template WHERE waba_id = ? AND language = ? AND status = 'APPROVED' "
                        + "AND call_permission ORDER BY updated_at DESC", (rs, i) -> read(rs), wabaId, language).stream()
                .filter(t -> t.variables().isEmpty() && placeholders(t.body()).isEmpty()).findFirst();
    }

    /** The message as the customer reads it, and the values for Meta in variable order */
    public record Filled(List<String> params, String preview) {
    }

    /**
     * Fills the variables from the lead's values, keyed by source. A missing value falls back to a neutral word, so a
     * message never goes out with a blank where a name should be.
     */
    public Filled fill(Template t, Map<String, String> sources) {
        return fill(t, sources, Map.of());
    }

    /**
     * The same, where some variables take their value from a column of an uploaded list (plan 26, phase 5): {@code fileValues}
     * is keyed by the variable's number. A blank cell falls back like a missing source value.
     */
    public Filled fill(Template t, Map<String, String> sources, Map<Integer, String> fileValues) {
        List<String> params = new ArrayList<>();
        String preview = t.body();
        for (Variable v : t.variables().stream().sorted(java.util.Comparator.comparingInt(Variable::index)).toList()) {
            String value = fileValues.containsKey(v.index()) ? fileValues.get(v.index()) : sources.get(v.source());
            if (value == null || value.isBlank()) {
                // The tenant's own fallback text (Settings, Variables) when it has one, else the built-in text
                value = sources.getOrDefault(TemplateVariableService.FALLBACK_PREFIX + v.source(), fallback(v.source()));
            }
            params.add(value);
            preview = preview.replace("{{" + v.index() + "}}", value);
        }
        return new Filled(params, preview);
    }

    static String fallback(String source) {
        return switch (source) {
            case "CUSTOMER_FIRST_NAME" -> "there";
            case "PRODUCT" -> "our services";
            case "DOCTOR" -> "our doctor";
            case "REP_FIRST_NAME" -> "our team";
            // Only shown in the pop-up preview: a send with no appointment is refused before it fills (see needsAppointment)
            case "APPOINTMENT_DATETIME" -> "your appointment time";
            case "APPOINTMENT_REF" -> "your appointment";
            case "BRANCH_ADDRESS" -> "our branch";
            case "BRANCH_PHONE" -> "our branch phone";
            default -> "us";
        };
    }

    private boolean customExists(String source) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM template_variable WHERE source = ?", Integer.class, source);
        return n != null && n > 0;
    }

    /** True when the template shows an appointment and this lead has none coming up: such a message is not sent */
    public boolean needsAppointment(Template t, Map<String, String> sources) {
        return t.variables().stream().anyMatch(v -> v.source().startsWith("APPOINTMENT_")
                && (sources.get(v.source()) == null || sources.get(v.source()).isBlank()));
    }

    /** The appointment's start as the customer reads it, in clinic time: "5 Dec 2026, 10:30 AM" */
    public static String appointmentDateTime(Instant start) {
        return APPOINTMENT_TIME.withZone(CLINIC_ZONE).format(start);
    }

    /** A short reference for the appointment: the first 8 characters of its id, upper case */
    public static String appointmentRef(UUID appointmentId) {
        return appointmentId.toString().substring(0, 8).toUpperCase(Locale.ROOT);
    }

    /** The WABA of a sending number, or null when the number is not saved */
    public String wabaOf(String phoneNumberId) {
        List<String> rows = jdbc.queryForList("SELECT waba_id FROM whatsapp_config WHERE phone_number_id = ?", String.class, phoneNumberId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ---- Writing (admins) ----

    /** Saves a new draft (id null) or changes a draft or rejected template. Approved or pending ones are not edited here. */
    public Template save(UserRef caller, UUID id, TemplateRequest request) {
        access.requireAdmin(caller);
        Sender sender = defaultSender().orElseThrow(() -> ApiException.badRequest("no_number",
                "Connect a WhatsApp number in Settings first. Templates belong to its WhatsApp Business Account."));
        String category = categoryOf(request.category());
        if (AUTHENTICATION.equals(category)) {
            request = authRequest(request);
        }
        List<Variable> variables = AUTHENTICATION.equals(category) ? List.of() : validate(request);
        String authJson = toJson(request.auth());
        String variablesJson = toJson(variables);
        List<String> buttons = validateButtons(request.buttons());
        String buttonsJson = toJsonList(buttons);
        boolean callPermission = validateCallPermission(request.callPermission(), buttons);
        UrlButton urlButton = validateUrlButton(request.urlButton(), buttons, callPermission);
        String urlJson = toJsonUrl(urlButton);
        String phoneJson = toJsonPhone(validatePhoneButton(request.phoneButton(), buttons, callPermission, urlButton));
        String headerFormat = request.headerKind();
        String headerText = request.mediaHeader() ? null : blankToNull(request.headerText());
        Timestamp now = Timestamp.from(clock.instant());
        if (id == null) {
            try {
                UUID created = jdbc.queryForObject(
                        "INSERT INTO whatsapp_template (tenant_id, waba_id, name, language, category, header_text, body, footer_text, variables, "
                                + "buttons, call_permission, header_format, auth_options, url_button, phone_button, created_by, created_at, updated_at) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, ?) RETURNING id",
                        UUID.class, tenant(), sender.wabaId(), request.name(), request.language(), category,
                        headerText, request.body(), blankToNull(request.footerText()), variablesJson, buttonsJson,
                        callPermission, headerFormat, authJson, urlJson, phoneJson, caller.id(), now, now);
                return get(created);
            } catch (org.springframework.dao.DuplicateKeyException e) {
                throw ApiException.conflict("template_exists", "A template with this name and language already exists");
            }
        }
        Template current = get(id);
        if (!"DRAFT".equals(current.status()) && !"REJECTED".equals(current.status())) {
            throw ApiException.conflict("not_editable", "Only a draft or a rejected template can be changed");
        }
        // A changed rejected template goes back to draft: it must be submitted again
        try {
            jdbc.update("UPDATE whatsapp_template SET name = ?, language = ?, category = ?, header_text = ?, body = ?, footer_text = ?, "
                            + "variables = CAST(? AS jsonb), buttons = CAST(? AS jsonb), call_permission = ?, header_format = ?, "
                            + "auth_options = CAST(? AS jsonb), url_button = CAST(? AS jsonb), phone_button = CAST(? AS jsonb), status = 'DRAFT', rejected_reason = NULL, updated_at = ? WHERE id = ?",
                    request.name(), request.language(), category, headerText, request.body(),
                    blankToNull(request.footerText()), variablesJson, buttonsJson, callPermission, headerFormat, authJson, urlJson, phoneJson, now, id);
            if (TEXT.equals(headerFormat)) {
                jdbc.update("DELETE FROM whatsapp_template_image WHERE template_id = ?", id);
            }
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw ApiException.conflict("template_exists", "A template with this name and language already exists");
        }
        return get(id);
    }

    /**
     * Sends the template to Meta for review. A new one is created; a rejected one that already has a Meta id is edited and
     * submitted again. Status becomes PENDING until Meta decides.
     */
    public Template submit(UserRef caller, UUID id) {
        access.requireAdmin(caller);
        Template t = get(id);
        if (!"DRAFT".equals(t.status()) && !"REJECTED".equals(t.status())) {
            throw ApiException.conflict("not_submittable", "This template is already with Meta or approved");
        }
        if (t.mediaHeader() && !t.hasImage()) {
            throw ApiException.badRequest("image_missing", "Add the header picture before you submit");
        }
        if (!t.complete()) {
            throw ApiException.badRequest("variables_missing", "Set every variable before you submit");
        }
        Sender sender = senderFor(t.wabaId()).orElseThrow(() -> ApiException.badRequest("no_number",
                "The number for this template's WhatsApp account is not saved any more"));
        String token = tokenFor(sender);
        String handle = t.mediaHeader() ? images.reviewHandle(token, sender.phoneNumberId(), images.get(id).orElseThrow()) : null;
        List<Map<String, Object>> components = components(t, handle);
        String metaId;
        if (t.metaId() != null && "REJECTED".equals(t.status())) {
            graph.editTemplate("template_submit", token, t.metaId(), Map.of("components", components));
            metaId = t.metaId();
        } else {
            metaId = graph.createTemplate("template_submit", token, t.wabaId(), Map.of(
                    "name", t.name(), "language", t.language(), "category", t.category(), "components", components));
        }
        if (metaId == null || metaId.isBlank()) {
            throw ApiException.badRequest("meta_no_id", "Meta accepted the template without an id. Try again, or check it in WhatsApp Manager.");
        }
        jdbc.update("UPDATE whatsapp_template SET meta_id = ?, status = 'PENDING', rejected_reason = NULL, synced_at = ?, updated_at = ? "
                + "WHERE id = ?", metaId, Timestamp.from(clock.instant()), Timestamp.from(clock.instant()), id);
        return get(id);
    }

    /** Shows or hides an approved template in the send pop-up. Only an approved, complete template can be shown. */
    public Template enable(UserRef caller, UUID id, boolean on) {
        access.requireAdmin(caller);
        Template t = get(id);
        if (on && t.authentication()) {
            throw ApiException.badRequest("auth_not_sendable", "An Authentication template sends one-time codes only, so it is never shown to reps");
        }
        if (on && !"APPROVED".equals(t.status())) {
            throw ApiException.conflict("not_approved", "Only an approved template can be shown to reps");
        }
        if (on && t.mediaHeader() && !t.hasImage()) {
            throw ApiException.badRequest("image_missing", "Add the header picture before you show it to reps");
        }
        if (on && !t.complete()) {
            throw ApiException.badRequest("variables_missing", "Set every variable before you show it to reps");
        }
        jdbc.update("UPDATE whatsapp_template SET enabled = ?, updated_at = ? WHERE id = ?", on, Timestamp.from(clock.instant()), id);
        return get(id);
    }

    /**
     * Sets where each {{n}} of an approved template comes from (the lead field and the example). Meta's text is not changed,
     * so nothing is sent to Meta. This is how a template imported from Meta gets its variables. Only approved templates.
     */
    public Template setVariables(UserRef caller, UUID id, List<Variable> variables) {
        access.requireAdmin(caller);
        Template t = get(id);
        if (!"APPROVED".equals(t.status())) {
            throw ApiException.conflict("not_approved", "Variables can be set on an approved template only");
        }
        if (t.authentication()) {
            throw ApiException.badRequest("auth_no_variables", "An Authentication template's only variable is the code");
        }
        // The same checks as a new template, against the stored text and buttons
        List<Variable> checked = validate(new TemplateRequest(t.name(), t.language(), t.headerText(), t.body(), t.footerText(),
                variables, t.category(), t.buttons(), t.callPermission()));
        jdbc.update("UPDATE whatsapp_template SET variables = CAST(? AS jsonb), updated_at = ? WHERE id = ?",
                toJson(checked), Timestamp.from(clock.instant()), id);
        return get(id);
    }

    /**
     * Deletes the template here and in Meta. Meta deletes every language with this name, so the other languages are
     * unlinked and become drafts here (a sync would show them again).
     */
    public void delete(UserRef caller, UUID id) {
        access.requireAdmin(caller);
        Template t = get(id);
        if (t.metaId() != null) {
            senderFor(t.wabaId()).ifPresent(s -> graph.deleteTemplate("template_delete", tokenFor(s), t.wabaId(), t.name()));
            jdbc.update("UPDATE whatsapp_template SET meta_id = NULL, status = 'DRAFT', updated_at = ? "
                    + "WHERE waba_id = ? AND name = ? AND id <> ?", Timestamp.from(clock.instant()), t.wabaId(), t.name(), id);
        }
        jdbc.update("DELETE FROM whatsapp_template WHERE id = ?", id);
    }

    // ---- The header picture (plan 14, image header) ----

    /**
     * Keeps the header picture of an image-header template. Any status: an approved template's picture can change, since
     * the picture is sent with each message (Meta reviewed only a sample).
     */
    public Template setImage(UserRef caller, UUID id, String fileName, byte[] bytes) {
        access.requireAdmin(caller);
        Template t = get(id);
        if (!t.mediaHeader()) {
            throw ApiException.conflict("not_image_header", "This template has no picture or video header");
        }
        images.save(id, t.headerFormat(), fileName, bytes, caller.id());
        jdbc.update("UPDATE whatsapp_template SET updated_at = ? WHERE id = ?", Timestamp.from(clock.instant()), id);
        return get(id);
    }

    /** Removes the picture of a draft or rejected template */
    public Template removeImage(UserRef caller, UUID id) {
        access.requireAdmin(caller);
        Template t = get(id);
        if (!"DRAFT".equals(t.status()) && !"REJECTED".equals(t.status())) {
            throw ApiException.conflict("not_editable", "Replace the picture instead: an approved template needs one");
        }
        images.remove(id);
        return get(id);
    }

    /** The picture, for the editor's preview (managers and admins) and the rep Templates page (only a template reps can send) */
    public TemplateImages.Image image(UserRef caller, UUID id) {
        if (!caller.isManager() && available(caller).stream().noneMatch(a -> a.id().equals(id))) {
            throw ApiException.notFound();
        }
        return images.get(id).orElseThrow(ApiException::notFound);
    }

    // ---- Meta sync and webhook ----

    /** Pulls every template of every WABA this tenant has a number on. Returns how many templates were seen. */
    public int syncTenant() {
        int seen = 0;
        for (Sender sender : senders()) {
            String token = tokenFor(sender);
            if (token.isBlank()) {
                continue;
            }
            // Heals a number saved before the account was kept on common.channel_number
            jdbc.update("UPDATE common.channel_number SET waba_id = ? WHERE provider = 'WHATSAPP' AND tenant_id = ? "
                    + "AND (waba_id IS NULL OR waba_id <> ?) AND external_id IN (SELECT phone_number_id FROM whatsapp_config WHERE waba_id = ?)",
                    sender.wabaId(), tenant(), sender.wabaId(), sender.wabaId());
            Set<String> metaIds = new HashSet<>();
            for (JsonNode t : graph.templates("template_sync", token, sender.wabaId())) {
                upsertFromMeta(sender.wabaId(), t);
                metaIds.add(t.path("id").asText());
                seen++;
            }
            // A template that Meta no longer lists (deleted in WhatsApp Manager) becomes a draft here
            for (Map<String, Object> row : jdbc.queryForList(
                    "SELECT id, meta_id FROM whatsapp_template WHERE waba_id = ? AND meta_id IS NOT NULL", sender.wabaId())) {
                if (!metaIds.contains(String.valueOf(row.get("meta_id")))) {
                    jdbc.update("UPDATE whatsapp_template SET meta_id = NULL, status = 'DRAFT', enabled = false, updated_at = ? WHERE id = ?",
                            Timestamp.from(clock.instant()), row.get("id"));
                }
            }
        }
        return seen;
    }

    /**
     * A status change from Meta (message_template_status_update). The account id comes from the entry; the template is found
     * by its Meta id. An unknown id is left for the next sync.
     */
    public void onWebhook(String wabaId, JsonNode value) {
        String metaId = value.path("message_template_id").asText(null);
        String status = mapStatus(value.path("event").asText(""));
        if (metaId == null || status == null) {
            return;
        }
        String reason = nullIfNone(value.path("reason").asText(null));
        jdbc.update("UPDATE whatsapp_template SET status = ?, rejected_reason = ?, synced_at = ?, updated_at = ? "
                + "WHERE meta_id = ? AND waba_id = ?", status, reason, Timestamp.from(clock.instant()),
                Timestamp.from(clock.instant()), metaId, wabaId);
    }

    /** The tenant that owns a WhatsApp Business Account, for routing a status webhook. Common schema: no tenant needed. */
    public Optional<String> tenantForWaba(String wabaId) {
        List<String> rows = jdbc.queryForList(
                "SELECT DISTINCT tenant_id FROM common.channel_number WHERE provider = 'WHATSAPP' AND waba_id = ?", String.class, wabaId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** The Meta app (TENANT or PLATFORM) of each number on this WhatsApp Business Account, for checking a status webhook's signer. */
    public Set<String> metaAppsOfWaba(String wabaId) {
        return new LinkedHashSet<>(jdbc.queryForList(
                "SELECT DISTINCT meta_app FROM common.channel_number WHERE provider = 'WHATSAPP' AND waba_id = ?", String.class, wabaId));
    }

    // ---- Helpers ----

    /** The category the request asks for; a missing one is Utility, the cheaper default. */
    static String categoryOf(String category) {
        if (category == null || category.isBlank()) {
            return "UTILITY";
        }
        String c = category.trim().toUpperCase();
        if (!CATEGORIES.contains(c)) {
            throw ApiException.badRequest("bad_category", "The category is Utility, Marketing or Authentication");
        }
        return c;
    }

    /**
     * An Authentication request as it is stored: the name and language checked, the extras checked, and Meta's own wording
     * in the body and footer (English; Meta uses its own words for the other languages). Header, variables, quick replies and
     * the call request are dropped: Meta allows none of them on a code template.
     */
    static TemplateRequest authRequest(TemplateRequest r) {
        if (r.name() == null || r.name().length() > 512 || !NAME.matcher(r.name()).matches()) {
            throw ApiException.badRequest("bad_name", "The name uses lowercase letters, digits and underscores only");
        }
        if (r.language() == null || !LANGUAGES.contains(r.language())) {
            throw ApiException.badRequest("bad_language", "The language is English (en) or Hindi (hi)");
        }
        AuthOptions a = validateAuth(r.auth());
        return new TemplateRequest(r.name(), r.language(), null, authBody(a), authFooter(a), List.of(), AUTHENTICATION,
                List.of(), false, TEXT, a);
    }

    /** The extras checked and tidied: expiry 1 to 90 or none, a known button type, a button text up to 25, the app for one-tap */
    static AuthOptions validateAuth(AuthOptions a) {
        AuthOptions in = a == null ? new AuthOptions(true, null, COPY_CODE, null, null, null) : a;
        Integer expiry = in.expiryMinutes();
        if (expiry != null && (expiry < 1 || expiry > MAX_EXPIRY_MINUTES)) {
            throw ApiException.badRequest("bad_expiry", "The code expires after 1 to " + MAX_EXPIRY_MINUTES + " minutes, or leave it empty");
        }
        String type = in.otpType() == null || in.otpType().isBlank() ? COPY_CODE : in.otpType().trim().toUpperCase();
        if (!COPY_CODE.equals(type) && !ONE_TAP.equals(type)) {
            throw ApiException.badRequest("bad_otp_type", "The code button is Copy code or One-tap autofill");
        }
        String text = blankToNull(in.buttonText() == null ? null : in.buttonText().trim());
        if (text != null && text.length() > MAX_BUTTON_TEXT) {
            throw ApiException.badRequest("bad_button", "A button text is at most " + MAX_BUTTON_TEXT + " characters");
        }
        String pkg = null;
        String hash = null;
        if (ONE_TAP.equals(type)) {
            pkg = in.packageName() == null ? "" : in.packageName().trim();
            hash = in.signatureHash() == null ? "" : in.signatureHash().trim();
            if (pkg.length() > 224 || !PACKAGE_NAME.matcher(pkg).matches()) {
                throw ApiException.badRequest("bad_package_name", "One-tap autofill needs your Android app's package name, such as com.example.app");
            }
            if (!SIGNATURE_HASH.matcher(hash).matches()) {
                throw ApiException.badRequest("bad_signature_hash", "One-tap autofill needs your app's 11-character signature hash");
            }
        }
        return new AuthOptions(!Boolean.FALSE.equals(in.securityNote()), expiry, type, text, pkg, hash);
    }

    /** Meta's English body of a code template, as the app shows it */
    static String authBody(AuthOptions a) {
        return "{{1}} is your verification code." + (Boolean.TRUE.equals(a.securityNote()) ? " For your security, do not share this code." : "");
    }

    /** Meta's English expiry line, or none */
    static String authFooter(AuthOptions a) {
        return a.expiryMinutes() == null ? null : "This code expires in " + a.expiryMinutes() + (a.expiryMinutes() == 1 ? " minute." : " minutes.");
    }

    /** Checks the request and returns its variables. Throws a bad-request error that names the problem. */
    List<Variable> validate(TemplateRequest r) {
        if (r.name() == null || r.name().length() > 512 || !NAME.matcher(r.name()).matches()) {
            throw ApiException.badRequest("bad_name", "The name uses lowercase letters, digits and underscores only");
        }
        if (r.language() == null || !LANGUAGES.contains(r.language())) {
            throw ApiException.badRequest("bad_language", "The language is English (en) or Hindi (hi)");
        }
        if (r.body() == null || r.body().isBlank() || r.body().length() > 1024) {
            throw ApiException.badRequest("bad_body", "The body is required and at most 1024 characters");
        }
        if (r.headerText() != null && r.headerText().length() > 60) {
            throw ApiException.badRequest("bad_header", "The header is at most 60 characters");
        }
        if (r.footerText() != null && r.footerText().length() > 60) {
            throw ApiException.badRequest("bad_footer", "The footer is at most 60 characters");
        }
        Set<Integer> needed = placeholders(r.body());
        List<Variable> vars = r.variables() == null ? List.of() : r.variables();
        if (vars.size() != needed.size()) {
            throw ApiException.badRequest("variables_mismatch", "Each {{n}} in the body needs one variable");
        }
        Set<Integer> given = new TreeSet<>();
        for (Variable v : vars) {
            if (!TemplateVariableService.isSource(v.source())) {
                throw ApiException.badRequest("bad_source", "Each variable comes from a lead field, a branch value, the business name or one of your own values");
            }
            if (v.source().startsWith(TemplateVariableService.CUSTOM_PREFIX) && !customExists(v.source())) {
                throw ApiException.badRequest("unknown_variable", "The value " + v.source().substring(TemplateVariableService.CUSTOM_PREFIX.length())
                        + " is not in Settings, Variables any more");
            }
            if (v.example() == null || v.example().isBlank() || v.example().length() > 60) {
                throw ApiException.badRequest("bad_example", "Each variable needs an example of up to 60 characters for Meta");
            }
            given.add(v.index());
        }
        if (!given.equals(needed)) {
            throw ApiException.badRequest("variables_mismatch", "The variables must match the {{n}} in the body");
        }
        return vars.stream().sorted(java.util.Comparator.comparingInt(Variable::index)).toList();
    }

    /** The quick-reply texts, trimmed and without blanks: at most 3, each at most 25 characters */
    static List<String> validateButtons(List<String> buttons) {
        if (buttons == null) {
            return List.of();
        }
        List<String> out = buttons.stream().map(b -> b == null ? "" : b.trim()).filter(b -> !b.isEmpty()).toList();
        if (out.size() > MAX_BUTTONS) {
            throw ApiException.badRequest("bad_buttons", "A template has at most " + MAX_BUTTONS + " buttons");
        }
        for (String b : out) {
            if (b.length() > MAX_BUTTON_TEXT) {
                throw ApiException.badRequest("bad_button", "A button text is at most " + MAX_BUTTON_TEXT + " characters");
            }
        }
        if (new java.util.HashSet<>(out).size() != out.size()) {
            throw ApiException.badRequest("bad_buttons", "Two buttons have the same text");
        }
        return out;
    }

    /**
     * The link button, checked: a text of up to 25 characters and an https address of up to 2000 with no {{variable}}. A
     * template has a link button or reply buttons, not both (the editor offers one kind), so it is refused with them.
     */
    static UrlButton validateUrlButton(UrlButton b, List<String> quickReplies, boolean callPermission) {
        if (b == null || (blankToNull(b.text()) == null && blankToNull(b.url()) == null)) {
            return null;
        }
        if (!quickReplies.isEmpty() || callPermission) {
            throw ApiException.badRequest("bad_button_mix", "A template has a link button or reply buttons, not both");
        }
        String text = b.text() == null ? "" : b.text().trim();
        String url = b.url() == null ? "" : b.url().trim();
        if (text.isEmpty() || text.length() > MAX_BUTTON_TEXT) {
            throw ApiException.badRequest("bad_button", "A button text is at most " + MAX_BUTTON_TEXT + " characters");
        }
        if (!url.startsWith("https://") || url.length() > MAX_URL || url.contains(" ") || url.contains("{{")) {
            throw ApiException.badRequest("bad_url", "The link must start with https://, have no spaces and no {{variables}}");
        }
        try {
            java.net.URI uri = new java.net.URI(url);
            if (uri.getHost() == null) {
                throw ApiException.badRequest("bad_url", "The link is not a valid web address");
            }
        } catch (java.net.URISyntaxException e) {
            throw ApiException.badRequest("bad_url", "The link is not a valid web address");
        }
        return new UrlButton(text, url);
    }

    /**
     * The phone button, checked: a text of up to 25 characters and a number in the international form (spaces and dashes are
     * dropped). It is one kind of button, so it is refused with a link button, reply buttons or the call-permission request.
     */
    static PhoneButton validatePhoneButton(PhoneButton b, List<String> quickReplies, boolean callPermission, UrlButton url) {
        if (b == null || (blankToNull(b.text()) == null && blankToNull(b.phone()) == null)) {
            return null;
        }
        if (!quickReplies.isEmpty() || callPermission || url != null) {
            throw ApiException.badRequest("bad_button_mix",
                    "A template has one kind of button: a phone button, a link button or reply buttons");
        }
        String text = b.text() == null ? "" : b.text().trim();
        String phone = b.phone() == null ? "" : b.phone().replaceAll("[\\s-]", "");
        if (text.isEmpty() || text.length() > MAX_BUTTON_TEXT) {
            throw ApiException.badRequest("bad_button", "A button text is at most " + MAX_BUTTON_TEXT + " characters");
        }
        if (!PHONE.matcher(phone).matches()) {
            throw ApiException.badRequest("bad_phone",
                    "The phone number must be in the international form, with + and the country code, such as +919876543210");
        }
        return new PhoneButton(text, phone);
    }

    /**
     * Whether the template asks for WhatsApp call permission (Meta's call_permission_request component). Meta's button
     * is fixed, so it is not combined with quick-reply buttons.
     */
    static boolean validateCallPermission(Boolean callPermission, List<String> buttons) {
        boolean on = Boolean.TRUE.equals(callPermission);
        if (on && !buttons.isEmpty()) {
            throw ApiException.badRequest("bad_buttons", "A call-permission template has WhatsApp's own button, so it can't have quick-reply buttons");
        }
        return on;
    }

    /** The distinct {{n}} numbers in a text, in order */
    static Set<Integer> placeholders(String text) {
        Set<Integer> out = new TreeSet<>();
        if (text == null) {
            return out;
        }
        Matcher m = PLACEHOLDER.matcher(text);
        while (m.find()) {
            out.add(Integer.parseInt(m.group(1)));
        }
        return out;
    }

    /** The Meta components: optional header, body (with examples for review), optional footer */
    List<Map<String, Object>> components(Template t) {
        return components(t, null);
    }

    /** With an image header, imageHandle is Meta's handle for the sample picture (its review needs one) */
    List<Map<String, Object>> components(Template t, String imageHandle) {
        if (t.authentication()) {
            return authComponents(t.auth() == null ? validateAuth(null) : t.auth());
        }
        List<Map<String, Object>> components = new ArrayList<>();
        if (t.mediaHeader()) {
            components.add(Map.of("type", "HEADER", "format", t.headerFormat(), "example", Map.of("header_handle", List.of(imageHandle))));
        } else if (t.headerText() != null) {
            components.add(Map.of("type", "HEADER", "format", "TEXT", "text", t.headerText()));
        }
        Map<String, Object> body = new HashMap<>();
        body.put("type", "BODY");
        body.put("text", t.body());
        if (!t.variables().isEmpty()) {
            body.put("example", Map.of("body_text", List.of(t.variables().stream().map(Variable::example).toList())));
        }
        components.add(body);
        if (t.footerText() != null) {
            components.add(Map.of("type", "FOOTER", "text", t.footerText()));
        }
        if (t.phoneButton() != null) {
            components.add(Map.of("type", "BUTTONS", "buttons", List.of(
                    Map.of("type", "PHONE_NUMBER", "text", t.phoneButton().text(), "phone_number", t.phoneButton().phone()))));
        }
        if (t.urlButton() != null) {
            components.add(Map.of("type", "BUTTONS", "buttons", List.of(
                    Map.of("type", "URL", "text", t.urlButton().text(), "url", t.urlButton().url()))));
        }
        if (!t.buttons().isEmpty()) {
            components.add(Map.of("type", "BUTTONS", "buttons", t.buttons().stream()
                    .map(text -> Map.of("type", "QUICK_REPLY", "text", text)).toList()));
        }
        if (t.callPermission()) {
            // WhatsApp's "Allow calls" request; it has no other fields (plan 11)
            components.add(Map.of("type", "call_permission_request"));
        }
        return components;
    }

    /**
     * Meta's components of a code template: the body says only whether the security note is added, the footer only the
     * expiry minutes, and the one button is the code button (Meta writes the words).
     */
    public static List<Map<String, Object>> authComponents(AuthOptions a) {
        List<Map<String, Object>> components = new ArrayList<>();
        components.add(Map.of("type", "BODY", "add_security_recommendation", Boolean.TRUE.equals(a.securityNote())));
        if (a.expiryMinutes() != null) {
            components.add(Map.of("type", "FOOTER", "code_expiration_minutes", a.expiryMinutes()));
        }
        Map<String, Object> button = new LinkedHashMap<>();
        button.put("type", "OTP");
        button.put("otp_type", a.otpType());
        if (a.buttonText() != null) {
            button.put("text", a.buttonText());
        }
        if (ONE_TAP.equals(a.otpType())) {
            button.put("supported_apps", List.of(Map.of("package_name", a.packageName(), "signature_hash", a.signatureHash())));
        }
        components.add(Map.of("type", "BUTTONS", "buttons", List.of(button)));
        return components;
    }

    /**
     * The extras of a code template as Meta lists it: the security note from the body's flag (or its English words), the
     * expiry from the footer, and the button type, text and app from its OTP button (Meta may list it as a URL button
     * whose address names the otp_type).
     */
    public static AuthOptions authFromMeta(JsonNode components) {
        boolean note = false;
        Integer expiry = null;
        String type = COPY_CODE;
        String text = null;
        String pkg = null;
        String hash = null;
        for (JsonNode c : components) {
            switch (c.path("type").asText("").toUpperCase()) {
                case "BODY" -> note = c.path("add_security_recommendation").asBoolean(false)
                        || c.path("text").asText("").toLowerCase(Locale.ROOT).contains("do not share");
                case "FOOTER" -> {
                    if (c.has("code_expiration_minutes")) {
                        expiry = c.path("code_expiration_minutes").asInt();
                    } else {
                        Matcher m = Pattern.compile("(\\d+)").matcher(c.path("text").asText(""));
                        expiry = m.find() ? Integer.valueOf(m.group(1)) : null;
                    }
                }
                case "BUTTONS" -> {
                    for (JsonNode b : c.path("buttons")) {
                        String otp = b.path("otp_type").asText("");
                        if (otp.isEmpty()) {
                            Matcher m = Pattern.compile("otp_type=([A-Z_]+)").matcher(b.path("url").asText(""));
                            otp = m.find() ? m.group(1) : "";
                        }
                        if (!otp.isEmpty()) {
                            type = ONE_TAP.equalsIgnoreCase(otp) ? ONE_TAP : COPY_CODE;
                            text = blankToNull(b.path("text").asText(null));
                            JsonNode app = b.path("supported_apps").path(0);
                            pkg = blankToNull(app.path("package_name").asText(b.path("package_name").asText(null)));
                            hash = blankToNull(app.path("signature_hash").asText(b.path("signature_hash").asText(null)));
                        }
                    }
                }
                default -> { }
            }
        }
        return new AuthOptions(note, expiry == null || expiry < 1 || expiry > MAX_EXPIRY_MINUTES ? null : expiry, type, text, pkg, hash);
    }

    /** Meta's status word to ours, or null for a status we don't track (FLAGGED, IN_APPEAL and the like) */
    static String mapStatus(String metaStatus) {
        return switch (metaStatus == null ? "" : metaStatus.toUpperCase()) {
            case "APPROVED", "PENDING", "REJECTED", "PAUSED", "DISABLED" -> metaStatus.toUpperCase();
            default -> null;
        };
    }

    private void upsertFromMeta(String wabaId, JsonNode t) {
        String metaId = t.path("id").asText();
        String name = t.path("name").asText();
        // Meta says "en_US" or "hi_IN"; the table keeps "en" or "hi". Other languages are not kept.
        String language = t.path("language").asText("en").toLowerCase();
        language = language.length() >= 2 ? language.substring(0, 2) : language;
        if (!LANGUAGES.contains(language)) {
            return;
        }
        String category = t.path("category").asText("").toUpperCase();
        if (!CATEGORIES.contains(category)) {
            return;
        }
        String status = Optional.ofNullable(mapStatus(t.path("status").asText(""))).orElse("PENDING");
        String reason = nullIfNone(t.path("rejected_reason").asText(null));
        Timestamp now = Timestamp.from(clock.instant());
        String headerFormat = TEXT;
        for (JsonNode c : t.path("components")) {
            String format = c.path("format").asText("").toUpperCase();
            if ("HEADER".equalsIgnoreCase(c.path("type").asText("")) && (IMAGE.equals(format) || VIDEO.equals(format))) {
                headerFormat = format;
            }
        }
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT id FROM whatsapp_template WHERE meta_id = ? OR (waba_id = ? AND name = ? AND language = ?) LIMIT 1",
                metaId, wabaId, name, language);
        String authJson = AUTHENTICATION.equals(category) ? toJson(authFromMeta(t.path("components"))) : null;
        if (!existing.isEmpty()) {
            jdbc.update("UPDATE whatsapp_template SET meta_id = ?, status = ?, category = ?, header_format = ?, rejected_reason = ?, "
                            + "auth_options = COALESCE(CAST(? AS jsonb), auth_options), synced_at = ?, updated_at = ? WHERE id = ?",
                    metaId, status, category, headerFormat, reason, authJson, now, now, existing.get(0).get("id"));
            return;
        }
        // Made in WhatsApp Manager: imported as a draft with no variables, so it is not offered until someone sets them
        String body = "";
        String header = null;
        String footer = null;
        List<String> buttons = new ArrayList<>();
        UrlButton urlButton = null;
        PhoneButton phoneButton = null;
        boolean callPermission = false;
        for (JsonNode c : t.path("components")) {
            switch (c.path("type").asText("").toUpperCase()) {
                case "CALL_PERMISSION_REQUEST" -> callPermission = true;
                case "BODY" -> body = c.path("text").asText("");
                case "HEADER" -> header = blankToNull(c.path("text").asText(null));
                case "FOOTER" -> footer = blankToNull(c.path("text").asText(null));
                case "BUTTONS" -> {
                    for (JsonNode b : c.path("buttons")) {
                        if ("QUICK_REPLY".equalsIgnoreCase(b.path("type").asText("")) && !b.path("text").asText("").isBlank()) {
                            buttons.add(b.path("text").asText());
                        }
                        if ("URL".equalsIgnoreCase(b.path("type").asText(""))) {
                            urlButton = new UrlButton(b.path("text").asText(""), b.path("url").asText(""));
                        }
                        if ("PHONE_NUMBER".equalsIgnoreCase(b.path("type").asText(""))) {
                            phoneButton = new PhoneButton(b.path("text").asText(""), b.path("phone_number").asText(""));
                        }
                    }
                }
                default -> { }
            }
        }
        if (authJson != null) {
            // A code template keeps Meta's words as they are; its button is not a quick reply
            AuthOptions a = authFromMeta(t.path("components"));
            body = body.isBlank() ? authBody(a) : body;
            footer = footer == null ? authFooter(a) : footer;
            buttons.clear();
            urlButton = null;
            phoneButton = null;
        }
        if (body.isBlank()) {
            return;
        }
        jdbc.update("INSERT INTO whatsapp_template (tenant_id, waba_id, meta_id, name, language, category, header_text, body, footer_text, "
                        + "buttons, call_permission, header_format, auth_options, url_button, phone_button, status, rejected_reason, enabled, synced_at, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, false, ?, ?, ?)",
                tenant(), wabaId, metaId, name, language, category, !TEXT.equals(headerFormat) ? null : header, body, footer,
                toJsonList(buttons), callPermission, headerFormat, authJson, toJsonUrl(urlButton), toJsonPhone(phoneButton), status,
                reason, now, now, now);
    }

    private Template get(UUID id) {
        List<Template> rows = jdbc.query("SELECT " + COLUMNS + " FROM whatsapp_template WHERE id = ?", (rs, i) -> read(rs), id);
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        return rows.get(0);
    }

    private Template read(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp synced = rs.getTimestamp("synced_at");
        return new Template(rs.getObject("id", UUID.class), rs.getString("waba_id"), rs.getString("meta_id"), rs.getString("name"),
                rs.getString("language"), rs.getString("category"), rs.getString("header_text"), rs.getString("body"),
                rs.getString("footer_text"), variables(rs.getString("variables")), rs.getString("status"),
                rs.getString("rejected_reason"), rs.getBoolean("enabled"), synced == null ? null : synced.toInstant(),
                buttons(rs.getString("buttons")), rs.getBoolean("call_permission"), rs.getString("header_format"),
                rs.getBoolean("has_image"), authOptions(rs.getString("auth_options")), urlButton(rs.getString("url_button")),
                phoneButton(rs.getString("phone_button")));
    }

    private PhoneButton phoneButton(String text) {
        try {
            return text == null ? null : json.readValue(text, PhoneButton.class);
        } catch (Exception e) {
            return null;
        }
    }

    private UrlButton urlButton(String text) {
        try {
            return text == null ? null : json.readValue(text, UrlButton.class);
        } catch (Exception e) {
            return null;
        }
    }

    private String toJsonPhone(PhoneButton b) {
        try {
            return b == null ? null : json.writeValueAsString(b);
        } catch (Exception e) {
            throw new IllegalStateException("Could not store the phone button");
        }
    }

    private String toJsonUrl(UrlButton b) {
        try {
            return b == null ? null : json.writeValueAsString(b);
        } catch (Exception e) {
            throw new IllegalStateException("Could not store the link button");
        }
    }

    private AuthOptions authOptions(String text) {
        try {
            return text == null ? null : json.readValue(text, AuthOptions.class);
        } catch (Exception e) {
            return null;
        }
    }

    private String toJson(AuthOptions auth) {
        try {
            return auth == null ? null : json.writeValueAsString(auth);
        } catch (Exception e) {
            throw new IllegalStateException("Could not store the code options");
        }
    }

    private List<String> buttons(String text) {
        try {
            return text == null ? List.of() : json.readValue(text, new TypeReference<List<String>>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }

    private String toJsonList(List<String> values) {
        try {
            return json.writeValueAsString(values == null ? List.of() : values);
        } catch (Exception e) {
            throw new IllegalStateException("Could not store the buttons");
        }
    }

    private List<Variable> variables(String text) {
        try {
            return text == null ? List.of() : json.readValue(text, new TypeReference<List<Variable>>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }

    private String toJson(List<Variable> variables) {
        try {
            return json.writeValueAsString(variables);
        } catch (Exception e) {
            throw new IllegalStateException("Could not store the variables");
        }
    }

    /** The default number's WABA, the one a new template belongs to */
    private Optional<Sender> defaultSender() {
        return jdbc.query("SELECT phone_number_id, waba_id FROM whatsapp_config WHERE is_default LIMIT 1",
                (rs, i) -> new Sender(rs.getString("phone_number_id"), rs.getString("waba_id"))).stream().findFirst();
    }

    /** A number of the given WABA, preferring the default one */
    private Optional<Sender> senderFor(String wabaId) {
        return jdbc.query("SELECT phone_number_id, waba_id FROM whatsapp_config WHERE waba_id = ? ORDER BY is_default DESC LIMIT 1",
                (rs, i) -> new Sender(rs.getString("phone_number_id"), rs.getString("waba_id")), wabaId).stream().findFirst();
    }

    /** One sender per WABA of the tenant */
    private List<Sender> senders() {
        return jdbc.query("SELECT DISTINCT ON (waba_id) phone_number_id, waba_id FROM whatsapp_config ORDER BY waba_id, is_default DESC",
                (rs, i) -> new Sender(rs.getString("phone_number_id"), rs.getString("waba_id")));
    }

    private String tokenFor(Sender sender) {
        return settings.accessToken(sender.phoneNumberId());
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static String nullIfNone(String s) {
        return s == null || s.isBlank() || "NONE".equals(s) ? null : s;
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
