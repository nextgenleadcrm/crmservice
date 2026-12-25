package com.kvs.crm.booking.service;

import com.kvs.crm.auth.service.BranchService;
import com.kvs.crm.channel.service.TemplateVariableService;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.channel.service.ContactMessenger;
import com.kvs.crm.channel.service.TemplateBindings;
import com.kvs.crm.channel.service.TemplateBindings.Purpose;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.channel.service.TemplateService.Filled;
import com.kvs.crm.channel.service.TemplateService.Template;
import com.kvs.crm.routing.service.BusinessHours;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Sends a booking message to a customer, using the approved WhatsApp template for that message. The variables are
 * filled from the lead and the appointment, by the sources the admin set in the app (plan 14). A failed send is
 * reported, never thrown: the booking or the cancel has already been saved, and the caller records the failure.
 */
@Service
public class BookingNotifier {

    static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("EEE d MMM h:mm a", Locale.ENGLISH);

    private static final String NO_NAME = "there";

    /** Which booking message is being sent */
    public enum Use { CONFIRMATION, RESCHEDULED, REMINDER, CANCELLED }

    /** What a booking message is about: the customer, the appointment and the doctor's name */
    public record Booking(UUID contactId, UUID appointmentId, String doctor, Instant startAt) {
    }

    private final ContactMessenger messenger;
    private final TemplateBindings bindings;
    private final TemplateService templates;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final WindowMessages windowMessages;

    public BookingNotifier(ContactMessenger messenger, TemplateBindings bindings, TemplateService templates, JdbcTemplate jdbc,
                           Clock clock, WindowMessages windowMessages) {
        this.windowMessages = windowMessages;
        this.messenger = messenger;
        this.bindings = bindings;
        this.templates = templates;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** What the appointment log calls this message: its template, or the message itself when no template is chosen */
    public String templateName(Use use) {
        String name = boundName(use);
        return name == null ? use.name().toLowerCase(java.util.Locale.ROOT) + " message" : name;
    }

    /** The template name the tenant chose for this message, or null. Runs in the tenant's context. */
    private String boundName(Use use) {
        return bindings.name(switch (use) {
            case CONFIRMATION -> Purpose.BOOKING_CONFIRMATION;
            case RESCHEDULED -> Purpose.BOOKING_RESCHEDULED;
            case REMINDER -> Purpose.BOOKING_REMINDER;
            case CANCELLED -> Purpose.BOOKING_CANCELLED;
        });
    }

    /** True when WhatsApp accepted the message */
    public boolean send(Use use, Booking booking) {
        return failure(use, booking) == null;
    }

    /**
     * Sends the message. Returns null when WhatsApp accepted it, otherwise the reason, so the appointment's event log
     * can say why a customer was not told. A missing or unfilled template is a reason too, never a message with
     * placeholders in it.
     */
    public String failure(Use use, Booking booking) {
        String name = boundName(use);
        try {
            Instant now = clock.instant();
            // Inside the customer's 24-hour window the message goes as plain text in the tenant's own words and the customer's
            // language (Settings, WhatsApp, Templates); no template is needed there
            if (insideWindow(booking.contactId())) {
                messenger.sendTextRecorded(booking.contactId(), windowText(use, booking), now);
                return null;
            }
            if (name == null) {
                return "no template is chosen for this message in Settings, WhatsApp, Templates";
            }
            // Outside it only the approved template is allowed, from the WhatsApp account of the number this customer is messaged from
            Optional<Template> found = messenger.approvedTemplate(booking.contactId(), name);
            if (found.isEmpty()) {
                return "no approved template named " + name + " on the WhatsApp account of the number this customer is messaged from";
            }
            Template template = found.get();
            if (!template.complete()) {
                return "template " + name + " has no variable sources set";
            }
            Filled filled = templates.fill(template, values(booking));
            messenger.sendTemplateRecorded(booking.contactId(), template, filled.params(), filled.preview(), now);
            return null;
        } catch (RuntimeException e) {
            String message = e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
            return message.length() > 300 ? message.substring(0, 300) : message;
        }
    }

    /** The plain-text message in the customer's language. English greets a customer without a name as "there"; the others leave it out. */
    private String windowText(Use use, Booking booking) {
        String language = windowMessages.languageFor(use, booking.contactId());
        Map<String, String> values = values(booking);
        values.put("APPOINTMENT_DATETIME", WindowMessages.dateTime(booking.startAt(), language));
        if (!WindowMessages.FALLBACK.equals(language) && NO_NAME.equals(values.get("CUSTOMER_FIRST_NAME"))) {
            values.put("CUSTOMER_FIRST_NAME", "");
        }
        return windowMessages.text(use, language, values);
    }

    /** The values for each template source, for this customer's appointment. Sources not listed fall back in TemplateService. */
    private Map<String, String> values(Booking booking) {
        Map<String, String> out = new HashMap<>();
        out.put("CUSTOMER_FIRST_NAME", greeting(booking.contactId()));
        out.put("DOCTOR", booking.doctor());
        out.put("BUSINESS_NAME", businessName());
        java.util.List<java.util.UUID> branch = jdbc.queryForList("SELECT d.branch_id FROM appointment a JOIN deals d ON d.id = a.deal_id WHERE a.id = ?", java.util.UUID.class, booking.appointmentId());
        out.putAll(BranchService.templateValues(jdbc, branch.isEmpty() ? null : branch.get(0)));
        out.putAll(TemplateVariableService.sendValues(jdbc));
        out.put("APPOINTMENT_DATETIME", TemplateService.appointmentDateTime(booking.startAt()));
        out.put("APPOINTMENT_REF", TemplateService.appointmentRef(booking.appointmentId()));
        return out;
    }

    /** The customer wrote to us within the last 24 hours, on any of the tenant's numbers */
    private boolean insideWindow(UUID contactId) {
        Timestamp last = jdbc.queryForObject("SELECT max(last_inbound_at) FROM conversations WHERE contact_id = ?",
                Timestamp.class, contactId);
        return last != null && last.toInstant().isAfter(clock.instant().minus(Duration.ofHours(24)));
    }

    /** The customer's first name for a message, or "there" when WhatsApp gave no name */
    public String greeting(UUID contactId) {
        String name = jdbc.queryForObject("SELECT name FROM contacts WHERE id = ?", String.class, contactId);
        if (name == null || name.isBlank()) {
            return NO_NAME;
        }
        return name.trim().split("\s+")[0];
    }

    /** The business name shown in the app's Settings, the same value the template pop-up uses */
    private String businessName() {
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        List<String> names = jdbc.queryForList("SELECT display_name FROM common.tenant_schemas WHERE tenant_id = ?", String.class, tenant);
        return names.isEmpty() || names.get(0) == null ? "" : names.get(0);
    }

    /** A time in the clinic's zone, for example "Sat 7 Dec 10:30 AM" */
    public String when(Instant at) {
        return at.atZone(BusinessHours.ZONE).format(WHEN);
    }
}
