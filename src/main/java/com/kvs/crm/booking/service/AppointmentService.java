package com.kvs.crm.booking.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.booking.service.BookingNotifier.Booking;
import com.kvs.crm.booking.service.BookingNotifier.Use;
import com.kvs.crm.booking.service.SlotService.DoctorTerms;
import com.kvs.crm.notification.service.LiveEvent;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.sales.service.LeadOutcomeService;
import com.kvs.crm.web.ApiException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Books, reschedules and changes appointments. The database's EXCLUDE constraint is the double-booking guard: a
 * second live booking of the same doctor's time fails with SQLSTATE 23P01, which becomes 409 SLOT_TAKEN and rolls
 * the whole change back (so a failed reschedule keeps the old booking).
 */
@Service
public class AppointmentService {

    static final int MAX_REASON = 200;
    static final Map<String, Set<String>> NEXT = Map.of(
            "BOOKED", Set.of("CONFIRMED", "CANCELLED", "COMPLETED", "NO_SHOW"),
            "CONFIRMED", Set.of("CANCELLED", "COMPLETED", "NO_SHOW"));

    public record BookRequest(UUID dealId, UUID doctorId, Instant startAt, String reason, @JsonProperty("notify") Boolean notifyCustomer) {
    }

    public record RescheduleRequest(Instant startAt, @JsonProperty("notify") Boolean notifyCustomer) {
    }

    public record StatusRequest(String status, String cancelReason, Integer version,
                                @JsonProperty("notify") Boolean notifyCustomer) {

        public StatusRequest(String status, String cancelReason, Integer version) {
            this(status, cancelReason, version, null);
        }
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final SlotService slots;
    private final LeadOutcomeService outcomes;
    private final BookingNotifier notifier;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    public AppointmentService(JdbcTemplate jdbc, LeadAccess access, SlotService slots, LeadOutcomeService outcomes,
                              BookingNotifier notifier, ApplicationEventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.slots = slots;
        this.outcomes = outcomes;
        this.notifier = notifier;
        this.events = events;
        this.clock = clock;
    }

    /** Books a slot for a lead. Returns the new appointment's id. */
    @Transactional
    public UUID book(UserRef caller, BookRequest r) {
        Instant now = clock.instant();
        access.requireView(caller, r.dealId());
        UUID contactId = lockLead(r.dealId());
        requireNoUpcoming(r.dealId(), now);
        requireReason(r.reason());
        DoctorTerms doctor = slots.requireBookable(r.doctorId(), r.startAt());
        requireDoctorAtLeadBranch(r.dealId(), r.doctorId());
        String tenant = tenant();
        releaseExpiredHolds(r.doctorId(), now);
        UUID id = insert(tenant, r.dealId(), contactId, doctor, r.startAt(), caller, null, r.reason(), now);
        event(tenant, id, "BOOKED", caller.id(), null, now);
        outcomes.appointmentBooked(r.dealId(), doctor.speciality(), r.startAt(), now);
        publishChange(tenant, r.dealId(), "appointment.booked", id, "BOOKED");
        if (Boolean.TRUE.equals(r.notifyCustomer())) {
            confirm(Use.CONFIRMATION, tenant, id, contactId, doctor, r.startAt(), now);
        }
        return id;
    }

    /**
     * Books the slot a customer chose in a WhatsApp flow, for the lead's doctor. No user is signed in: the appointment's
     * source is BOT and booked_by is NULL. It sends no message: the flow says what to tell the customer. A slot that is
     * not offered any more, or was taken, is 409 SLOT_TAKEN or 400 not_a_slot, so the flow can ask again.
     *
     * The engine runs inside the customer's message transaction, where a database error from the EXCLUDE constraint
     * would abort everything, so the slot is checked free here, with the lead locked, before the insert.
     */
    @Transactional
    public UUID bookForCustomer(UUID dealId, Instant startAt) {
        UUID contactId = lockLead(dealId);
        List<UUID> doctors = jdbc.query("SELECT doctor_id FROM deals WHERE id = ?", (rs, i) -> rs.getObject("doctor_id", UUID.class), dealId);
        UUID doctorId = doctors.isEmpty() ? null : doctors.get(0);
        if (doctorId == null) {
            throw ApiException.badRequest("no_doctor", "The lead has no doctor to book with");
        }
        return bookLocked(dealId, contactId, doctorId, startAt, "BOT", "Booked by the customer in WhatsApp");
    }

    /**
     * Books the time the AI agent offered and the customer agreed to (docs/plans/21-ai-agents.md, booking). The offer names the
     * doctor, so the lead's doctor is changed to match. Same checks and same rows as the customer's own booking. Nothing is
     * sent here: the agent sends its confirmation after this returns, and a refused time sends nothing but a handover.
     */
    @Transactional
    public UUID bookForAgent(UUID dealId, UUID doctorId, Instant startAt) {
        UUID contactId = lockLead(dealId);
        jdbc.update("UPDATE deals SET doctor_id = ? WHERE id = ? AND doctor_id IS DISTINCT FROM ?", doctorId, dealId, doctorId);
        return bookLocked(dealId, contactId, doctorId, startAt, "BOT", "Booked by the AI agent in WhatsApp");
    }

    /** The lead is locked; the booking is checked and written here. A refused time throws, and the transaction rolls back. */
    private UUID bookLocked(UUID dealId, UUID contactId, UUID doctorId, Instant startAt, String source, String note) {
        Instant now = clock.instant();
        requireNoUpcoming(dealId, now);
        DoctorTerms doctor = slots.requireBookable(doctorId, startAt);
        requireDoctorAtLeadBranch(dealId, doctorId);
        releaseExpiredHolds(doctorId, now);
        Integer taken = jdbc.queryForObject("SELECT count(*) FROM appointment WHERE doctor_id = ? AND status IN ('HELD','BOOKED','CONFIRMED') "
                + "AND tstzrange(start_at, end_at) && tstzrange(?, ?)", Integer.class, doctorId, Timestamp.from(startAt),
                Timestamp.from(startAt.plus(Duration.ofMinutes(doctor.slotMinutes()))));
        if (taken != null && taken > 0) {
            throw ApiException.conflict("SLOT_TAKEN", "That slot was just taken");
        }
        String tenant = tenant();
        UUID id = insertRow(tenant, dealId, contactId, doctor, startAt, source, null, null, null, now);
        event(tenant, id, "BOOKED", null, note, now);
        outcomes.appointmentBooked(dealId, doctor.speciality(), startAt, now);
        publishChange(tenant, dealId, "appointment.booked", id, "BOOKED");
        return id;
    }

    /**
     * Moves a live appointment. The old row is cancelled first, so its slot is free for the new one; both changes
     * are in one transaction, so a refused new slot leaves the old booking as it was.
     */
    @Transactional
    public UUID reschedule(UserRef caller, UUID appointmentId, RescheduleRequest r) {
        Instant now = clock.instant();
        Appt old = lockAppointment(appointmentId);
        access.requireView(caller, old.dealId());
        if (!LIVE.contains(old.status())) {
            throw ApiException.conflict("bad_transition", "Only a booked or confirmed appointment can move");
        }
        UUID contactId = lockLead(old.dealId());
        DoctorTerms doctor = slots.requireBookable(old.doctorId(), r.startAt());
        String tenant = tenant();
        jdbc.update("UPDATE appointment SET status = 'CANCELLED', cancel_reason = 'RESCHEDULED', version = version + 1, "
                + "updated_at = ? WHERE id = ?", Timestamp.from(now), appointmentId);
        event(tenant, appointmentId, "CANCELLED", caller.id(), "RESCHEDULED", now);
        UUID id = insert(tenant, old.dealId(), contactId, doctor, r.startAt(), caller, appointmentId, old.reason(), now);
        event(tenant, id, "RESCHEDULED", caller.id(), "from " + appointmentId, now);
        outcomes.appointmentBooked(old.dealId(), doctor.speciality(), r.startAt(), now);
        publishChange(tenant, old.dealId(), "appointment.changed", id, "RESCHEDULED");
        if (Boolean.TRUE.equals(r.notifyCustomer())) {
            confirm(Use.RESCHEDULED, tenant, id, contactId, doctor, r.startAt(), now);
        }
        return id;
    }

    /**
     * Confirms, cancels, or marks attended or no-show. Cancel and no-show send the lead to Follow-up with a task for
     * its owner. Attended wins the lead at the doctor's fee. Returns true when the customer was to be told of a
     * cancellation and the message could not be sent.
     */
    @Transactional
    public boolean changeStatus(UserRef caller, UUID appointmentId, StatusRequest r) {
        Instant now = clock.instant();
        Appt appt = lockAppointment(appointmentId);
        access.requireView(caller, appt.dealId());
        if (r.version() != null && r.version() != appt.version()) {
            throw ApiException.conflict("version_conflict", "The appointment changed since you opened it. Reload and try again.");
        }
        String target = r.status() == null ? "" : r.status();
        if (!Set.of("CONFIRMED", "CANCELLED", "COMPLETED", "NO_SHOW").contains(target)) {
            throw ApiException.badRequest("bad_status", "status must be CONFIRMED, CANCELLED, COMPLETED or NO_SHOW");
        }
        if (!NEXT.getOrDefault(appt.status(), Set.of()).contains(target)) {
            throw ApiException.conflict("bad_transition", appt.status() + " cannot change to " + target);
        }
        String tenant = tenant();
        jdbc.update("UPDATE appointment SET status = ?, cancel_reason = COALESCE(?, cancel_reason), version = version + 1, "
                + "updated_at = ? WHERE id = ?", target, blankToNull(r.cancelReason()), Timestamp.from(now), appointmentId);
        event(tenant, appointmentId, target, caller.id(), blankToNull(r.cancelReason()), now);
        switch (target) {
            case "CANCELLED", "NO_SHOW" -> outcomes.needsRebook(appt.dealId(), hasUpcoming(appt.dealId(), now), now);
            case "COMPLETED" -> outcomes.converted(appt.dealId(), doctorFee(appt.doctorId()), now);
            default -> {
            }
        }
        boolean notTold = false;
        if ("CANCELLED".equals(target) && Boolean.TRUE.equals(r.notifyCustomer())) {
            UUID contactId = jdbc.queryForObject("SELECT contact_id FROM appointment WHERE id = ?", UUID.class, appointmentId);
            Instant startAt = jdbc.queryForObject("SELECT start_at FROM appointment WHERE id = ?", Timestamp.class, appointmentId).toInstant();
            String doctorName = jdbc.queryForObject("SELECT name FROM doctor WHERE id = ?", String.class, appt.doctorId());
            String failure = notifier.failure(Use.CANCELLED, new Booking(contactId, appointmentId, doctorName, startAt));
            if (failure != null) {
                event(tenant, appointmentId, "NOTIFY_FAILED", null, notifier.templateName(Use.CANCELLED) + ": " + failure, now);
                notTold = true;
            }
        }
        publishChange(tenant, appt.dealId(), "appointment.changed", appointmentId, target);
        return notTold;
    }

    /**
     * Whether the message that went with a new booking or a moved one could not be sent. The appointment is saved all the
     * same, so the caller must say that the customer was not told. Only for an id that book or reschedule just returned.
     */
    public boolean notifyFailed(UUID appointmentId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM appointment_event "
                + "WHERE appointment_id = ? AND type = 'NOTIFY_FAILED')", Boolean.class, appointmentId));
    }

    /** Live appointments of one lead, newest first, for the lead's drawer */
    public List<Map<String, Object>> forDeal(UserRef caller, UUID dealId) {
        access.requireView(caller, dealId);
        return jdbc.queryForList("SELECT a.id, a.doctor_id AS \"doctorId\", d.name AS \"doctorName\", "
                + "d.speciality AS \"doctorSpeciality\", a.start_at AS \"startAt\", "
                + "a.end_at AS \"endAt\", a.status, a.source, a.reason, a.cancel_reason AS \"cancelReason\", a.version "
                + "FROM appointment a JOIN doctor d ON d.id = a.doctor_id WHERE a.deal_id = ? AND a.status <> 'HELD' "
                + "ORDER BY a.start_at DESC", dealId);
    }

    /** The most days one range of the appointments view may span: six weeks, a month's calendar grid */
    public static final int MAX_RANGE_DAYS = 42;

    /**
     * The day view for one date. A rep sees their own leads only. Only a manager may ask for scope "all", and the
     * phone numbers are masked for everyone but a manager.
     */
    public List<Map<String, Object>> dayView(UserRef caller, LocalDate date, UUID doctorId, String scope) {
        return rangeView(caller, date, date, doctorId, scope);
    }

    /**
     * The appointments of the IST days from {@code first} to {@code last}, both included, for the week and month views
     * of the Appointments page: at most {@link #MAX_RANGE_DAYS} days. The same rows and rules as the day view.
     */
    public List<Map<String, Object>> rangeView(UserRef caller, LocalDate first, LocalDate last, UUID doctorId, String scope) {
        if (first == null || last == null) {
            throw ApiException.badRequest("date_required", "Give a date, or both from and to");
        }
        if (last.isBefore(first)) {
            throw ApiException.badRequest("bad_range", "The range ends before it starts");
        }
        if (ChronoUnit.DAYS.between(first, last) + 1 > MAX_RANGE_DAYS) {
            throw ApiException.badRequest("range_too_long", "A range can span at most " + MAX_RANGE_DAYS + " days");
        }
        boolean all = "all".equals(scope) || (scope == null && caller.isManager());
        if (all && !caller.isManager()) {
            throw ApiException.forbidden("managers_only", "Only a manager can see every doctor's day");
        }
        Instant from = first.atStartOfDay(BusinessHours.ZONE).toInstant();
        Instant to = last.plusDays(1).atStartOfDay(BusinessHours.ZONE).toInstant();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT a.id, a.deal_id AS \"dealId\", a.doctor_id AS \"doctorId\", d.name AS \"doctorName\", "
                        + "d.speciality AS \"doctorSpeciality\", c.name AS \"customerName\", "
                        + "a.start_at AS \"startAt\", a.end_at AS \"endAt\", a.status, a.source, c.phone AS \"phone\", "
                        + "a.cancel_reason AS \"cancelReason\", a.version "
                        + "FROM appointment a JOIN doctor d ON d.id = a.doctor_id JOIN contacts c ON c.id = a.contact_id "
                        + "JOIN deals dl ON dl.id = a.deal_id "
                        + "WHERE a.start_at >= ? AND a.start_at < ? AND a.status <> 'HELD' "
                        + "AND (CAST(? AS uuid) IS NULL OR a.doctor_id = CAST(? AS uuid)) "
                        + "AND (CAST(? AS boolean) OR dl.assigned_to = CAST(? AS uuid)) "
                        + "ORDER BY d.name, a.start_at",
                Timestamp.from(from), Timestamp.from(to), doctorId, doctorId, all, caller.id());
        if (!caller.isManager()) {
            rows.forEach(row -> row.put("phone", mask((String) row.get("phone"))));
        }
        return rows;
    }

    /** Cancels a lead's live appointments when the lead is marked Lost. Runs after that change commits. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void cancelForLostLead(UUID dealId) {
        Instant now = clock.instant();
        String tenant = tenant();
        List<Map<String, Object>> live = jdbc.queryForList(
                "SELECT a.id, a.contact_id AS \"contactId\", a.doctor_id AS \"doctorId\", a.start_at AS \"startAt\" "
                        + "FROM appointment a WHERE a.deal_id = ? AND a.status IN ('BOOKED','CONFIRMED') AND a.start_at >= ?",
                dealId, Timestamp.from(now));
        for (Map<String, Object> row : live) {
            UUID id = (UUID) row.get("id");
            UUID contactId = (UUID) row.get("contactId");
            jdbc.update("UPDATE appointment SET status = 'CANCELLED', cancel_reason = 'Lead closed', version = version + 1, "
                    + "updated_at = ? WHERE id = ?", Timestamp.from(now), id);
            event(tenant, id, "CANCELLED", null, "Lead closed", now);
            Instant at = ((java.sql.Timestamp) row.get("startAt")).toInstant();
            String doctorName = jdbc.queryForObject("SELECT name FROM doctor WHERE id = ?", String.class, row.get("doctorId"));
            String failure = notifier.failure(Use.CANCELLED, new Booking(contactId, id, doctorName, at));
            if (failure != null) {
                event(tenant, id, "NOTIFY_FAILED", null, notifier.templateName(Use.CANCELLED) + ": " + failure, now);
            }
        }
    }

    // ---- helpers ----

    private static final Set<String> LIVE = Set.of("BOOKED", "CONFIRMED");

    private record Appt(UUID dealId, UUID doctorId, String status, int version, String reason) {
    }

    private Appt lockAppointment(UUID appointmentId) {
        List<Appt> rows = jdbc.query("SELECT deal_id, doctor_id, status, version, reason FROM appointment WHERE id = ? FOR UPDATE",
                (rs, i) -> new Appt(rs.getObject("deal_id", UUID.class), rs.getObject("doctor_id", UUID.class),
                        rs.getString("status"), rs.getInt("version"), rs.getString("reason")), appointmentId);
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        return rows.get(0);
    }

    /** Locks the lead row for the rest of the transaction, so two bookings for one lead run one at a time */
    private UUID lockLead(UUID dealId) {
        List<UUID> rows = jdbc.queryForList("SELECT contact_id FROM deals WHERE id = ? FOR UPDATE", UUID.class, dealId);
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        return rows.get(0);
    }

    /** An expired bot hold must not block a slot, even before the reminder tick has deleted it */
    private void releaseExpiredHolds(UUID doctorId, Instant now) {
        Timestamp at = Timestamp.from(now);
        jdbc.update("DELETE FROM appointment_event WHERE appointment_id IN (SELECT id FROM appointment "
                + "WHERE doctor_id = ? AND status = 'HELD' AND hold_expires_at < ?)", doctorId, at);
        jdbc.update("DELETE FROM appointment WHERE doctor_id = ? AND status = 'HELD' AND hold_expires_at < ?", doctorId, at);
    }

    /** A doctor works at one branch: a lead is booked only with a doctor of its own branch */
    private void requireDoctorAtLeadBranch(UUID dealId, UUID doctorId) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM doctor d JOIN deals x ON x.id = ? "
                + "WHERE d.id = ? AND d.branch_id = x.branch_id", Integer.class, dealId, doctorId);
        if (count == null || count == 0) {
            throw ApiException.badRequest("doctor_other_branch", "That doctor works at another branch. Pick a doctor of this lead's branch.");
        }
    }

    private boolean hasUpcoming(UUID dealId, Instant now) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM appointment WHERE deal_id = ? AND status IN ('BOOKED','CONFIRMED') "
                + "AND start_at >= ?", Integer.class, dealId, Timestamp.from(now));
        return count != null && count > 0;
    }

    private void requireNoUpcoming(UUID dealId, Instant now) {
        if (hasUpcoming(dealId, now)) {
            throw ApiException.conflict("ALREADY_BOOKED", "This lead already has an upcoming appointment. Reschedule it instead.");
        }
    }

    private static void requireReason(String reason) {
        if (reason != null && reason.length() > MAX_REASON) {
            throw ApiException.badRequest("reason_too_long", "Keep the reason under " + MAX_REASON + " characters");
        }
    }

    private UUID insert(String tenant, UUID dealId, UUID contactId, DoctorTerms doctor, Instant startAt, UserRef by,
                        UUID rescheduledFrom, String reason, Instant now) {
        return insertRow(tenant, dealId, contactId, doctor, startAt, by.isManager() ? "MANAGER" : "REP", by.id(),
                rescheduledFrom, reason, now);
    }

    private UUID insertRow(String tenant, UUID dealId, UUID contactId, DoctorTerms doctor, Instant startAt, String source, UUID bookedBy,
                           UUID rescheduledFrom, String reason, Instant now) {
        Instant endAt = startAt.plus(Duration.ofMinutes(doctor.slotMinutes()));
        try {
            return jdbc.queryForObject(
                    "INSERT INTO appointment (tenant_id, deal_id, contact_id, doctor_id, start_at, end_at, status, source, "
                            + "reason, booked_by, rescheduled_from, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, 'BOOKED', ?, ?, ?, ?, ?, ?) RETURNING id",
                    UUID.class, tenant, dealId, contactId, doctor.id(), Timestamp.from(startAt), Timestamp.from(endAt),
                    source, blankToNull(reason), bookedBy, rescheduledFrom, Timestamp.from(now), Timestamp.from(now));
        } catch (DataIntegrityViolationException e) {
            if (isSlotConflict(e)) {
                throw ApiException.conflict("SLOT_TAKEN", "That slot was just taken");
            }
            throw e;
        }
    }

    /** The EXCLUDE constraint's violation is SQLSTATE 23P01 (exclusion_violation) somewhere in the cause chain */
    static boolean isSlotConflict(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && "23P01".equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    private void confirm(Use use, String tenant, UUID id, UUID contactId, DoctorTerms doctor, Instant startAt, Instant now) {
        String failure = notifier.failure(use, new Booking(contactId, id, doctor.name(), startAt));
        if (failure != null) {
            event(tenant, id, "NOTIFY_FAILED", null, notifier.templateName(use) + ": " + failure, now);
        }
    }

    private void event(String tenant, UUID appointmentId, String type, UUID byUser, String note, Instant now) {
        jdbc.update("INSERT INTO appointment_event (tenant_id, appointment_id, type, by_user, note, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", tenant, appointmentId, type, byUser, note, Timestamp.from(now));
    }

    private void publishChange(String tenant, UUID dealId, String type, UUID appointmentId, String status) {
        UUID owner = jdbc.query("SELECT assigned_to FROM deals WHERE id = ?", rs -> {
            return rs.next() ? rs.getObject("assigned_to", UUID.class) : null;
        }, dealId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("appointmentId", appointmentId);
        data.put("dealId", dealId);
        data.put("status", status);
        events.publishEvent(LiveEvent.toOwnerAndManagers(tenant, owner, type, data));
    }

    private BigDecimal doctorFee(UUID doctorId) {
        return jdbc.queryForObject("SELECT fee FROM doctor WHERE id = ?", BigDecimal.class, doctorId);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /** Keeps the last four digits: "+91 ****1234" */
    static String mask(String phone) {
        if (phone == null || phone.length() <= 4) {
            return "****";
        }
        return "****" + phone.substring(phone.length() - 4);
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
