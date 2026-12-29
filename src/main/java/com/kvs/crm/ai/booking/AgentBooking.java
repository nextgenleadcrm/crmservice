package com.kvs.crm.ai.booking;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.booking.service.SlotService;
import com.kvs.crm.booking.service.SlotService.DoctorTerms;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * What the agent may book (docs/plans/21-ai-agents.md, booking). Off unless the tenant's setting ai_booking_enabled is true.
 * The agent never sees an id: a time is a code (S1, S2 ...) that the server maps back to a doctor and a start, and the
 * offer it made is kept on the conversation until the customer agrees or it expires.
 */
@Component
public class AgentBooking {

    public static final String SETTING = "ai_booking_enabled";
    /** Days ahead the agent may offer, counted from today */
    static final int DAYS = 7;
    /** Times the agent may see at once: the prompt stays small */
    static final int MAX_TIMES = 30;
    /** How long an offer waits for the customer's agreement */
    public static final Duration OFFER_TTL = Duration.ofMinutes(30);

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("EEE d MMM yyyy, h:mm a", Locale.ENGLISH);

    /** One time the agent may offer: the code it uses, and what the server books for it */
    public record Offer(String code, UUID doctorId, String doctorName, Instant startAt, int slotMinutes) {

        /** What the customer is told about the time: the doctor, the day and the time in India */
        public String describe() {
            return doctorName + ", " + startAt.atZone(BusinessHours.ZONE).format(WHEN) + " (India time)";
        }
    }

    /** The times of one branch. Empty when the lead has no branch. */
    public record Offers(List<Offer> offers) {
        public Optional<Offer> find(String code) {
            return offers.stream().filter(o -> o.code().equals(code)).findFirst();
        }
    }

    /** The offer waiting for the customer's agreement */
    public record Pending(UUID doctorId, String doctorName, Instant startAt, Instant expiresAt) {

        /** The same words the customer is shown */
        public String describe() {
            return doctorName + ", " + startAt.atZone(BusinessHours.ZONE).format(WHEN) + " (India time)";
        }
    }

    private final JdbcTemplate jdbc;
    private final SlotService slots;
    private final Clock clock;
    private final LeadAccess access;

    public AgentBooking(JdbcTemplate jdbc, SlotService slots, Clock clock, LeadAccess access) {
        this.jdbc = jdbc;
        this.slots = slots;
        this.clock = clock;
        this.access = access;
    }

    /** True when the tenant has turned booking on. Read on each call, so a change applies at once. */
    public boolean enabled() {
        List<String> rows = jdbc.queryForList("SELECT value FROM tenant_setting WHERE name = ?", String.class, SETTING);
        return !rows.isEmpty() && "true".equals(rows.get(0).trim());
    }

    /** Managers and admins read whether the agent may book. No row saved means off. */
    public boolean view(UserRef caller) {
        access.requireManager(caller);
        return enabled();
    }

    /** Admins only. Updates the tenant's one row and writes an audit row. Returns the value now saved. */
    @Transactional
    public boolean set(UserRef caller, Boolean on) {
        access.requireAdmin(caller);
        if (on == null) {
            throw ApiException.badRequest("booking_enabled_required", "Say whether the agent may book (enabled: true or false).");
        }
        jdbc.update("INSERT INTO tenant_setting (name, value, updated_by, updated_at) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
                SETTING, String.valueOf(on), caller.id(), Timestamp.from(clock.instant()));
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, 'saved', ?::text[], 'ok', ?)",
                "ai.booking", "{enabled}", caller.id());
        return enabled();
    }

    /**
     * The branch's active doctors' free times for the next days, earliest first, with codes S1, S2 ... The caller checks
     * {@link #enabled()} first: nothing is offered when the branch is unknown.
     */
    public Offers offersFor(UUID branchId) {
        if (branchId == null) {
            return new Offers(List.of());
        }
        LocalDate today = clock.instant().atZone(BusinessHours.ZONE).toLocalDate();
        LocalDate last = today.plusDays(DAYS - 1);
        List<Offer> all = new ArrayList<>();
        for (UUID doctorId : doctorsOf(branchId)) {
            DoctorTerms doctor = slots.terms(doctorId);
            for (var slot : slots.free(doctorId, today, last).slots()) {
                all.add(new Offer(null, doctorId, doctor.name(), slot.startAt(), doctor.slotMinutes()));
            }
        }
        all.sort(Comparator.comparing(Offer::startAt).thenComparing(Offer::doctorName));
        List<Offer> coded = new ArrayList<>();
        for (int i = 0; i < Math.min(all.size(), MAX_TIMES); i++) {
            Offer o = all.get(i);
            coded.add(new Offer("S" + (i + 1), o.doctorId(), o.doctorName(), o.startAt(), o.slotMinutes()));
        }
        return new Offers(coded);
    }

    /** The offer waiting for the customer, or null when there is none or it has expired */
    public Pending pending(UUID conversationId) {
        List<Pending> rows = jdbc.query("SELECT c.ai_offer_doctor_id, d.name, c.ai_offer_start_at, c.ai_offer_expires_at "
                        + "FROM conversations c LEFT JOIN doctor d ON d.id = c.ai_offer_doctor_id WHERE c.id = ? AND c.ai_offer_doctor_id IS NOT NULL",
                (rs, i) -> new Pending(rs.getObject(1, UUID.class), rs.getString(2), rs.getTimestamp(3).toInstant(),
                        rs.getTimestamp(4).toInstant()), conversationId);
        if (rows.isEmpty() || !rows.get(0).expiresAt().isAfter(clock.instant())) {
            return null;
        }
        return rows.get(0);
    }

    /** Keeps the time the agent offered, until the customer agrees or it expires */
    public void offer(UUID conversationId, Offer offer) {
        jdbc.update("UPDATE conversations SET ai_offer_doctor_id = ?, ai_offer_start_at = ?, ai_offer_expires_at = ? WHERE id = ?",
                offer.doctorId(), Timestamp.from(offer.startAt()), Timestamp.from(clock.instant().plus(OFFER_TTL)), conversationId);
    }

    public void clear(UUID conversationId) {
        jdbc.update("UPDATE conversations SET ai_offer_doctor_id = NULL, ai_offer_start_at = NULL, ai_offer_expires_at = NULL WHERE id = ?",
                conversationId);
    }

    private List<UUID> doctorsOf(UUID branchId) {
        return jdbc.query("SELECT id FROM doctor WHERE branch_id = ? AND active AND deleted_at IS NULL ORDER BY name, id",
                (rs, i) -> rs.getObject(1, UUID.class), branchId);
    }
}
