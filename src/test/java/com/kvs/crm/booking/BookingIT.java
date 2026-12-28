package com.kvs.crm.booking;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.booking.controller.AppointmentController;
import com.kvs.crm.booking.service.AppointmentService;
import com.kvs.crm.booking.service.AppointmentService.BookRequest;
import com.kvs.crm.booking.service.AppointmentService.RescheduleRequest;
import com.kvs.crm.booking.service.WindowMessages;
import com.kvs.crm.booking.service.AppointmentService.StatusRequest;
import com.kvs.crm.booking.service.DoctorService;
import com.kvs.crm.booking.service.DoctorService.Input;
import com.kvs.crm.booking.service.ReminderService;
import com.kvs.crm.booking.service.SlotService;
import com.kvs.crm.channel.service.TemplateBindings;
import com.kvs.crm.channel.service.WhatsAppClient;
import com.kvs.crm.sales.service.LeadStageService;
import com.kvs.crm.sales.service.LeadStageService.Patch;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.security.Principal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Doctor appointments on the real wacrm_test database: the double-booking guard, reschedules, holds, time off, the
 * lead lifecycle, lost leads, and reminders. The clock is Monday 7 Dec 2026, 11:00 IST.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class BookingIT {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;
    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");
    static final UserRef REP_USER = new UserRef(RAVI, "REP");
    static final String DOCTOR_PREFIX = "TEST-";
    /** A second branch for these tests only: setUp adds it and tearDown removes it */
    static final UUID OTHER_BRANCH = UUID.fromString("33333333-0000-4000-8000-000000000003");

    @Autowired AppointmentService appointments;
    @Autowired AppointmentController controller;
    @Autowired DoctorService doctors;
    @Autowired SlotService slots;
    @Autowired LeadStageService leadStages;
    @Autowired ReminderService reminders;
    @Autowired TemplateBindings bindings;
    @Autowired WindowMessages windowMessages;
    @Autowired JdbcTemplate jdbc;

    /** The WhatsApp client is replaced, so no message reaches Meta. Tests choose whether a send succeeds. */
    @MockBean WhatsAppClient whatsapp;

    private UUID doctor;

    @BeforeEach
    void setUp() {
        cleanAll();
        // Other test classes leave WhatsApp numbers on other WABAs; the booking templates live on this one
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_config");
        tenantNumber(jdbc, "1000000000000001", true);
        approvedBookingTemplates();
        jdbc.update("INSERT INTO " + SCHEMA + ".branch (id, tenant_id, code, name) VALUES (?, ?, 'TEST-OTHER', 'TEST other branch')",
                OTHER_BRANCH, TENANT);
        doctor = doctorAt(MAIN_BRANCH);
    }

    /** An active doctor at a branch, Monday to Saturday 10:00 to 19:00 */
    private UUID doctorAt(UUID branch) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + SCHEMA + ".doctor (id, tenant_id, name, speciality, languages, slot_minutes, fee, active, branch_id) "
                + "VALUES (?, ?, ?, 'General physician', '{en}', 15, 500.00, true, ?)", id, TENANT, DOCTOR_PREFIX + id, branch);
        for (int dow = 1; dow <= 6; dow++) {
            jdbc.update("INSERT INTO " + SCHEMA + ".doctor_schedule (tenant_id, doctor_id, day_of_week, start_time, end_time) "
                    + "VALUES (?, ?, ?, time '10:00', time '19:00')", TENANT, id, dow);
        }
        return id;
    }

    @AfterEach
    void tearDown() {
        cleanAll();
    }

    private void cleanAll() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".template_binding");
        jdbc.update("DELETE FROM " + SCHEMA + ".window_message");
        jdbc.update("DELETE FROM " + SCHEMA + ".tenant_setting WHERE name = 'window_message_languages'");
        jdbc.update("DELETE FROM " + SCHEMA + ".settings_audit WHERE area = 'booking.window_message'");
        jdbc.update("DELETE FROM " + SCHEMA + ".settings_audit WHERE area = 'channel.template_binding'");
        jdbc.update("DELETE FROM " + SCHEMA + ".doctor_time_off WHERE doctor_id IN (SELECT id FROM " + SCHEMA
                + ".doctor WHERE name LIKE '" + DOCTOR_PREFIX + "%')");
        jdbc.update("DELETE FROM " + SCHEMA + ".doctor_schedule WHERE doctor_id IN (SELECT id FROM " + SCHEMA
                + ".doctor WHERE name LIKE '" + DOCTOR_PREFIX + "%')");
        jdbc.update("DELETE FROM " + SCHEMA + ".doctor WHERE name LIKE '" + DOCTOR_PREFIX + "%'");
        jdbc.update("DELETE FROM " + SCHEMA + ".branch WHERE id = ?", OTHER_BRANCH);
    }

    // ---- helpers ----

    /** A time on a day in December 2026, in IST */
    static Instant at(int day, int hour, int minute) {
        return LocalDate.of(2026, 12, day).atTime(hour, minute).atZone(com.kvs.crm.routing.service.BusinessHours.ZONE).toInstant();
    }

    private static <T> T as(Supplier<T> action) {
        return TenantContext.callAs(TENANT, () -> action.get());
    }

    private static void asRun(Runnable action) {
        TenantContext.callAs(TENANT, () -> {
            action.run();
            return null;
        });
    }

    /** The error code of a refused call, or null when it succeeded */
    private static String codeOf(Runnable action) {
        try {
            asRun(action);
            return null;
        } catch (ApiException e) {
            return e.code();
        }
    }

    private UUID book(UserRef caller, UUID lead, Instant start) {
        return as(() -> appointments.book(caller, new BookRequest(lead, doctor, start, null, false)));
    }

    private String status(UUID appointment) {
        return jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".appointment WHERE id = ?", String.class, appointment);
    }

    private Instant followUpOf(UUID lead) {
        return jdbc.queryForObject("SELECT next_follow_up_at FROM " + SCHEMA + ".deals WHERE id = ?", java.sql.Timestamp.class, lead)
                .toInstant();
    }

    private String stageOf(UUID lead) {
        return jdbc.queryForObject("SELECT s.code FROM " + SCHEMA + ".deals d JOIN " + SCHEMA + ".pipeline_stages s "
                + "ON s.id = d.stage_id WHERE d.id = ?", String.class, lead);
    }

    private List<String> eventTypes(UUID appointment) {
        return jdbc.queryForList("SELECT type FROM " + SCHEMA + ".appointment_event WHERE appointment_id = ? ORDER BY created_at",
                String.class, appointment);
    }

    // ---- the double-booking guard ----

    @Test
    void twentyParallelBookingsOfOneSlotLeaveExactlyOne() throws Exception {
        List<UUID> leads = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            leads.add(newLead(jdbc, null, null));
        }
        ExecutorService pool = Executors.newFixedThreadPool(20);
        List<Future<String>> results = new ArrayList<>();
        Instant slot = at(7, 14, 0);
        for (UUID lead : leads) {
            results.add(pool.submit(() -> {
                try {
                    book(MANAGER_USER, lead, slot);
                    return "BOOKED";
                } catch (ApiException e) {
                    return e.code();
                }
            }));
        }
        List<String> outcomes = new ArrayList<>();
        for (Future<String> f : results) {
            outcomes.add(f.get());
        }
        pool.shutdown();

        assertThat(outcomes).filteredOn("BOOKED"::equals).hasSize(1);
        assertThat(outcomes).filteredOn("SLOT_TAKEN"::equals).hasSize(19);
        Integer live = jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".appointment WHERE doctor_id = ? "
                + "AND status IN ('BOOKED','CONFIRMED')", Integer.class, doctor);
        assertThat(live).isEqualTo(1);
    }

    @Test
    void aCancelledSlotCanBeBookedAgain() {
        UUID first = book(MANAGER_USER, newLead(jdbc, null, null), at(7, 14, 0));
        asRun(() -> appointments.changeStatus(MANAGER_USER, first, new StatusRequest("CANCELLED", "patient asked", null)));

        UUID lead = newLead(jdbc, null, null);
        assertThat(book(MANAGER_USER, lead, at(7, 14, 0))).isNotEqualTo(first);
    }

    @Test
    void aLiveSlotOfAnotherLengthStillBlocksTheSameStart() {
        book(MANAGER_USER, newLead(jdbc, null, null), at(7, 14, 0));
        jdbc.update("UPDATE " + SCHEMA + ".doctor SET slot_minutes = 30 WHERE id = ?", doctor);

        assertThat(codeOf(() -> book(MANAGER_USER, newLead(jdbc, null, null), at(7, 14, 0)))).isEqualTo("SLOT_TAKEN");
        assertThat(codeOf(() -> book(MANAGER_USER, newLead(jdbc, null, null), at(7, 14, 30)))).isNull();
    }

    @Test
    void aFailedRescheduleKeepsTheOldBooking() {
        UUID lead = newLead(jdbc, null, null);
        UUID first = book(MANAGER_USER, lead, at(7, 14, 0));
        book(MANAGER_USER, newLead(jdbc, null, null), at(7, 15, 0));

        assertThat(codeOf(() -> appointments.reschedule(MANAGER_USER, first, new RescheduleRequest(at(7, 15, 0), false))))
                .isEqualTo("SLOT_TAKEN");
        assertThat(status(first)).isEqualTo("BOOKED");
        assertThat(jdbc.queryForObject("SELECT start_at FROM " + SCHEMA + ".appointment WHERE id = ?", java.sql.Timestamp.class, first)
                .toInstant()).isEqualTo(at(7, 14, 0));
    }

    @Test
    void aRescheduleReleasesTheOldSlotAndLinksTheNewOne() {
        UUID lead = newLead(jdbc, null, null);
        UUID first = book(MANAGER_USER, lead, at(7, 14, 0));
        UUID moved = as(() -> appointments.reschedule(MANAGER_USER, first, new RescheduleRequest(at(7, 16, 0), false)));

        assertThat(status(first)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT cancel_reason FROM " + SCHEMA + ".appointment WHERE id = ?", String.class, first))
                .isEqualTo("RESCHEDULED");
        assertThat(jdbc.queryForObject("SELECT rescheduled_from FROM " + SCHEMA + ".appointment WHERE id = ?", UUID.class, moved))
                .isEqualTo(first);
        assertThat(status(moved)).isEqualTo("BOOKED");
    }

    // ---- holds, time off and slot rules ----

    @Test
    void aLiveHoldBlocksABookingAndAnExpiredHoldFrees() {
        // The bot's hold: a HELD row for 5 minutes, on a lead of its own
        UUID holdLead = newLead(jdbc, null, null);
        jdbc.update("INSERT INTO " + SCHEMA + ".appointment (tenant_id, deal_id, contact_id, doctor_id, start_at, end_at, status, "
                        + "source, hold_expires_at) SELECT ?, ?, contact_id, ?, ?, ?, 'HELD', 'BOT', ? FROM " + SCHEMA + ".deals WHERE id = ?",
                TENANT, holdLead, doctor, ts(at(7, 16, 0)), ts(at(7, 16, 15)), ts(NOW.plus(Duration.ofMinutes(5))), holdLead);

        assertThat(as(() -> slots.free(doctor, LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 7)).slots()).stream()
                .anyMatch(s -> s.startAt().equals(at(7, 16, 0)))).isFalse();
        assertThat(codeOf(() -> book(MANAGER_USER, newLead(jdbc, null, null), at(7, 16, 0)))).isEqualTo("SLOT_TAKEN");

        jdbc.update("UPDATE " + SCHEMA + ".appointment SET hold_expires_at = ? WHERE deal_id = ?", ts(NOW.minus(Duration.ofMinutes(1))), holdLead);
        assertThat(codeOf(() -> book(MANAGER_USER, newLead(jdbc, null, null), at(7, 16, 0)))).isNull();
    }

    private static java.sql.Timestamp ts(Instant i) {
        return java.sql.Timestamp.from(i);
    }

    @Test
    void timeOffHidesSlotsAndListsTheAppointmentsItCovers() {
        UUID covered = book(MANAGER_USER, newLead(jdbc, null, null), at(7, 16, 0));
        Map<String, Object> off = as(() -> doctors.addTimeOff(MANAGER_USER, doctor, at(7, 15, 0), at(7, 17, 0), "conference"));

        assertThat((List<?>) off.get("affectedAppointments")).hasSize(1);
        assertThat(covered).isNotNull();
        assertThat(codeOf(() -> book(MANAGER_USER, newLead(jdbc, null, null), at(7, 15, 30)))).isEqualTo("SLOT_TAKEN");
        assertThat(as(() -> slots.free(doctor, LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 7)).slots()).stream()
                .anyMatch(s -> s.startAt().equals(at(7, 15, 0)))).isFalse();
    }

    @Test
    void slotsOutsideTheRulesAreRefusedAsNotASlot() {
        assertThat(codeOf(() -> book(MANAGER_USER, newLead(jdbc, null, null), at(7, 11, 30)))).as("inside minimum notice")
                .isEqualTo("not_a_slot");
        assertThat(codeOf(() -> book(MANAGER_USER, newLead(jdbc, null, null), at(7, 20, 0)))).as("after hours").isEqualTo("not_a_slot");
        assertThat(codeOf(() -> book(MANAGER_USER, newLead(jdbc, null, null), at(6, 14, 0)))).as("Sunday 6 Dec, in the past").isEqualTo("not_a_slot");
        assertThat(codeOf(() -> book(MANAGER_USER, newLead(jdbc, null, null), at(22, 14, 0)))).as("beyond the horizon")
                .isEqualTo("not_a_slot");
        assertThat(codeOf(() -> book(MANAGER_USER, newLead(jdbc, null, null), at(13, 14, 0)))).as("Sunday").isEqualTo("not_a_slot");
        assertThat(codeOf(() -> book(MANAGER_USER, newLead(jdbc, null, null), at(7, 14, 7)))).as("not aligned").isEqualTo("not_a_slot");
    }

    // ---- who may book ----

    @Test
    void aRepBooksOnlyTheirOwnLeads() {
        UUID mine = newLead(jdbc, null, null);
        owns(jdbc, mine, RAVI);
        UUID theirs = newLead(jdbc, null, null);
        owns(jdbc, theirs, MEENA);

        assertThat(codeOf(() -> book(REP_USER, theirs, at(7, 14, 0)))).isEqualTo("not_found");
        assertThat(codeOf(() -> book(REP_USER, mine, at(7, 14, 0)))).isNull();
    }

    @Test
    void onlyAManagerCreatesDoctors() {
        assertThat(codeOf(() -> doctors.create(REP_USER, new Input("TEST-New", "Dermatologist", List.of("en"),
                15, BigDecimal.TEN, true, MAIN_BRANCH))))
                .isEqualTo("managers_only");
    }

    @Test
    void theDoctorListGivesLanguagesAsAPlainListAndHidesPausedDoctorsFromReps() {
        jdbc.update("UPDATE " + SCHEMA + ".doctor SET languages = '{en,hi}' WHERE id = ?", doctor);
        Map<String, Object> mine = as(() -> doctors.list(REP_USER, null, null, null, false)).stream()
                .filter(d -> doctor.equals(d.get("id"))).findFirst().orElseThrow();
        assertThat(mine.get("languages")).isEqualTo(List.of("en", "hi"));
        assertThat(mine.get("branchId")).isEqualTo(MAIN_BRANCH);

        jdbc.update("UPDATE " + SCHEMA + ".doctor SET active = false WHERE id = ?", doctor);
        assertThat(as(() -> doctors.list(REP_USER, null, null, null, false))).noneMatch(d -> doctor.equals(d.get("id")));
        assertThat(as(() -> doctors.list(MANAGER_USER, null, null, null, true))).anyMatch(d -> doctor.equals(d.get("id")));
        assertThat(codeOf(() -> doctors.list(REP_USER, null, null, null, true))).isEqualTo("managers_only");
    }

    @Test
    void aDoctorIsListedOnlyAtTheBranchTheyWorkAt() {
        assertThat(as(() -> doctors.list(REP_USER, MAIN_BRANCH, null, null, false))).anyMatch(d -> doctor.equals(d.get("id")));
        assertThat(as(() -> doctors.list(REP_USER, OTHER_BRANCH, null, null, false))).noneMatch(d -> doctor.equals(d.get("id")));
    }

    @Test
    void aLeadIsBookedOnlyWithADoctorOfItsOwnBranch() {
        UUID elsewhere = doctorAt(OTHER_BRANCH);
        UUID lead = newLead(jdbc, null, null);
        assertThat(codeOf(() -> appointments.book(MANAGER_USER, new BookRequest(lead, elsewhere, at(7, 14, 0), null, false))))
                .isEqualTo("doctor_other_branch");
        assertThat(codeOf(() -> book(MANAGER_USER, lead, at(7, 14, 0)))).isNull();
    }

    @Test
    void aDoctorNeedsAnActiveBranch() {
        assertThat(codeOf(() -> doctors.create(MANAGER_USER, new Input("TEST-NoBranch", "Dermatologist", List.of("en"),
                15, BigDecimal.TEN, true, null)))).isEqualTo("branch_required");
        assertThat(codeOf(() -> doctors.create(MANAGER_USER, new Input("TEST-Unknown", "Dermatologist", List.of("en"),
                15, BigDecimal.TEN, true, UUID.fromString("44444444-0000-4000-8000-000000000004"))))).isEqualTo("bad_branch");
    }

    @Test
    void aDoctorWithAnOpenAppointmentCannotBeDeleted() {
        UUID lead = newLead(jdbc, null, null);
        book(MANAGER_USER, lead, at(7, 14, 0));
        assertThat(codeOf(() -> doctors.delete(MANAGER_USER, doctor, NOW))).isEqualTo("doctor_has_open_appointments");
        assertThat(as(() -> doctors.list(MANAGER_USER, null, null, null, true))).anyMatch(d -> doctor.equals(d.get("id")));
    }

    @Test
    void aDoctorWithOnlyCancelledOrPastAppointmentsIsDeletedAndHidden() {
        UUID lead = newLead(jdbc, null, null);
        UUID appointment = book(MANAGER_USER, lead, at(7, 14, 0));
        jdbc.update("UPDATE " + SCHEMA + ".appointment SET status = 'CANCELLED' WHERE id = ?", appointment);
        assertThat(codeOf(() -> doctors.delete(MANAGER_USER, doctor, NOW))).isNull();

        assertThat(as(() -> doctors.list(MANAGER_USER, null, null, null, true))).noneMatch(d -> doctor.equals(d.get("id")));
        assertThat(as(() -> doctors.list(REP_USER, null, null, null, false))).noneMatch(d -> doctor.equals(d.get("id")));
        assertThat(codeOf(() -> doctors.update(MANAGER_USER, doctor, new Input(null, null, null, null, null, true, null))))
                .isNotNull();
    }

    @Test
    void anAppointmentOnAnEarlierDayDoesNotBlockDelete() {
        UUID lead = newLead(jdbc, null, null);
        UUID appointment = book(MANAGER_USER, lead, at(7, 14, 0));
        jdbc.update("UPDATE " + SCHEMA + ".appointment SET start_at = ?, end_at = ? WHERE id = ?",
                java.sql.Timestamp.from(at(6, 14, 0)),
                java.sql.Timestamp.from(at(6, 14, 15)), appointment);
        assertThat(codeOf(() -> doctors.delete(MANAGER_USER, doctor, NOW))).isNull();
    }

    @Test
    void anAppointmentLaterTodayBlocksDelete() {
        UUID lead = newLead(jdbc, null, null);
        book(MANAGER_USER, lead, at(7, 18, 0));
        assertThat(codeOf(() -> doctors.delete(MANAGER_USER, doctor, at(7, 9, 0))))
                .isEqualTo("doctor_has_open_appointments");
    }

    // ---- lead lifecycle ----

    @Test
    void bookingQualifiesTheLeadAndSetsItsFollowUpToTheSlot() {
        UUID lead = newLead(jdbc, null, null);
        book(MANAGER_USER, lead, at(7, 14, 0));

        assertThat(stageOf(lead)).isEqualTo("QUALIFIED");
        assertThat(jdbc.queryForObject("SELECT next_follow_up_at FROM " + SCHEMA + ".deals WHERE id = ?", java.sql.Timestamp.class, lead)
                .toInstant()).isEqualTo(at(7, 14, 0));
    }

    @Test
    void attendedWinsTheLeadAtTheDoctorsFee() {
        UUID lead = newLead(jdbc, null, null);
        UUID appt = book(MANAGER_USER, lead, at(7, 14, 0));
        asRun(() -> appointments.changeStatus(MANAGER_USER, appt, new StatusRequest("COMPLETED", null, null)));

        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".deals WHERE id = ?", String.class, lead)).isEqualTo("won");
        assertThat(jdbc.queryForObject("SELECT value FROM " + SCHEMA + ".deals WHERE id = ?", BigDecimal.class, lead))
                .isEqualByComparingTo("500.00");
    }

    @Test
    void noShowAndCancelSendTheLeadToFollowUpWithATask() {
        UUID noShowLead = newLead(jdbc, null, null);
        UUID noShow = book(MANAGER_USER, noShowLead, at(7, 14, 0));
        asRun(() -> appointments.changeStatus(MANAGER_USER, noShow, new StatusRequest("NO_SHOW", null, null)));
        assertThat(stageOf(noShowLead)).isEqualTo("FOLLOW_UP");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".task WHERE deal_id = ? AND type = 'FOLLOW_UP'",
                Integer.class, noShowLead)).isEqualTo(1);
        // Both apps build Tasks from the follow-up date, so it moves from the old slot to now
        assertThat(followUpOf(noShowLead)).isEqualTo(NOW);

        UUID cancelLead = newLead(jdbc, null, null);
        UUID cancelled = book(MANAGER_USER, cancelLead, at(7, 15, 0));
        asRun(() -> appointments.changeStatus(MANAGER_USER, cancelled, new StatusRequest("CANCELLED", "rescheduling", null)));
        assertThat(stageOf(cancelLead)).isEqualTo("FOLLOW_UP");
        assertThat(followUpOf(cancelLead)).isEqualTo(NOW);
    }

    @Test
    void anOldVisitMarkedNoShowKeepsTheDateOfTheNewBooking() {
        UUID lead = newLead(jdbc, null, null);
        UUID old = book(MANAGER_USER, lead, at(7, 14, 0));
        // The first visit's time has passed and nobody marked it, so the lead can be booked again
        jdbc.update("UPDATE " + SCHEMA + ".appointment SET start_at = ?, end_at = ? WHERE id = ?", ts(at(7, 10, 0)), ts(at(7, 10, 15)), old);
        book(MANAGER_USER, lead, at(8, 11, 0));

        asRun(() -> appointments.changeStatus(MANAGER_USER, old, new StatusRequest("NO_SHOW", null, null)));

        assertThat(followUpOf(lead)).isEqualTo(at(8, 11, 0));
    }

    @Test
    void anOutcomeOnAFinishedAppointmentIsRefused() {
        UUID appt = book(MANAGER_USER, newLead(jdbc, null, null), at(7, 14, 0));
        asRun(() -> appointments.changeStatus(MANAGER_USER, appt, new StatusRequest("COMPLETED", null, null)));

        assertThat(codeOf(() -> appointments.changeStatus(MANAGER_USER, appt, new StatusRequest("NO_SHOW", null, null))))
                .isEqualTo("bad_transition");
    }

    @Test
    void markingALeadLostCancelsItsAppointment() {
        UUID lead = newLead(jdbc, null, null);
        UUID appt = book(MANAGER_USER, lead, at(7, 14, 0));

        asRun(() -> leadStages.patch(MANAGER_USER, lead, new Patch(null, "lost", "PRICE", null, null, null, null, null), NOW));

        assertThat(status(appt)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT cancel_reason FROM " + SCHEMA + ".appointment WHERE id = ?", String.class, appt))
                .isEqualTo("Lead closed");
    }

    // ---- reminders and the outcome prompt ----

    @Test
    void aReminderIsSentOnceEvenWhenTheTickRunsAgain() {
        UUID appt = book(MANAGER_USER, newLead(jdbc, null, null), at(8, 11, 0));
        // 24 hours before 8 Dec 11:00 is 7 Dec 11:00, which is NOW

        asRun(() -> reminders.tick(NOW));
        asRun(() -> reminders.tick(NOW));

        assertThat(eventTypes(appt).stream().filter("REMINDER_SENT"::equals).count()).isEqualTo(1);
    }

    @Test
    void aFailedReminderIsRecordedAndRaisesAnAlertOnce() {
        when(whatsapp.sendTemplate(any(), any(), any(), any(), any())).thenThrow(new RuntimeException("Meta is down"));
        UUID lead = newLead(jdbc, null, null);
        UUID appt = book(MANAGER_USER, lead, at(7, 13, 0));

        asRun(() -> reminders.tick(NOW));
        asRun(() -> reminders.tick(NOW));

        assertThat(eventTypes(appt)).contains("REMINDER_FAILED");
        Integer alerts = jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".alert WHERE deal_id = ? "
                + "AND type = 'INTEGRATION_ERROR'", Integer.class, lead);
        assertThat(alerts).isEqualTo(1);
    }

    @Test
    void twoHoursAfterTheSlotTheOutcomeIsAskedForOnce() {
        UUID appt = book(MANAGER_USER, newLead(jdbc, null, null), at(7, 14, 0));
        Instant later = at(7, 16, 30);

        asRun(() -> reminders.tick(later));
        asRun(() -> reminders.tick(later));

        assertThat(eventTypes(appt).stream().filter("NEEDS_OUTCOME"::equals).count()).isEqualTo(1);
    }

    @Test
    void aDayViewMasksPhonesForARepButNotForAManager() {
        UUID mine = newLead(jdbc, null, null);
        owns(jdbc, mine, RAVI);
        book(REP_USER, mine, at(7, 14, 0));
        book(MANAGER_USER, newLead(jdbc, null, null), at(7, 15, 0));

        List<Map<String, Object>> rep = as(() -> appointments.dayView(REP_USER, LocalDate.of(2026, 12, 7), null, null));
        assertThat(rep).hasSize(1);
        assertThat((String) rep.get(0).get("phone")).startsWith("****");

        List<Map<String, Object>> manager = as(() -> appointments.dayView(MANAGER_USER, LocalDate.of(2026, 12, 7), null, "all"));
        assertThat(manager).hasSize(2);
        assertThat((String) manager.get(0).get("phone")).doesNotStartWith("****");
    }

    // ---- the week and month views: a range of days ----

    @Test
    void aRangeViewHasEveryDayFromTheFirstToTheLastIncluded() {
        book(MANAGER_USER, newLead(jdbc, null, null), at(7, 14, 0));
        book(MANAGER_USER, newLead(jdbc, null, null), at(9, 11, 0));
        book(MANAGER_USER, newLead(jdbc, null, null), at(12, 18, 45));   // Saturday, the last slot of the day
        book(MANAGER_USER, newLead(jdbc, null, null), at(14, 10, 0));    // the Monday after

        LocalDate monday = LocalDate.of(2026, 12, 7);
        List<Map<String, Object>> week = as(() -> appointments.rangeView(MANAGER_USER, monday, monday.plusDays(6), doctor, "all"));
        assertThat(week).extracting(r -> ((Timestamp) r.get("startAt")).toInstant())
                .containsExactly(at(7, 14, 0), at(9, 11, 0), at(12, 18, 45));

        List<Map<String, Object>> twoDays = as(() -> appointments.rangeView(MANAGER_USER, monday.plusDays(1), monday.plusDays(2), doctor, "all"));
        assertThat(twoDays).hasSize(1);
        // one day as a range is the day view
        assertThat(as(() -> appointments.rangeView(MANAGER_USER, monday, monday, doctor, "all")))
                .isEqualTo(as(() -> appointments.dayView(MANAGER_USER, monday, doctor, "all")));
    }

    @Test
    void aRangeViewKeepsARepToTheirOwnLeads() {
        UUID mine = newLead(jdbc, null, null);
        owns(jdbc, mine, RAVI);
        book(REP_USER, mine, at(8, 14, 0));
        book(MANAGER_USER, newLead(jdbc, null, null), at(9, 15, 0));
        LocalDate monday = LocalDate.of(2026, 12, 7);

        List<Map<String, Object>> rep = as(() -> appointments.rangeView(REP_USER, monday, monday.plusDays(6), null, null));
        assertThat(rep).hasSize(1);
        assertThat((String) rep.get(0).get("phone")).startsWith("****");
        assertThat(codeOf(() -> appointments.rangeView(REP_USER, monday, monday.plusDays(6), null, "all"))).isEqualTo("managers_only");
    }

    @Test
    void aRangeSpansAtMostSixWeeksAndEndsOnOrAfterItsFirstDay() {
        LocalDate first = LocalDate.of(2026, 12, 7);
        book(MANAGER_USER, newLead(jdbc, null, null), at(7, 14, 0));

        assertThat(as(() -> appointments.rangeView(MANAGER_USER, first, first.plusDays(41), doctor, "all"))).hasSize(1);
        assertThat(codeOf(() -> appointments.rangeView(MANAGER_USER, first, first.plusDays(42), doctor, "all"))).isEqualTo("range_too_long");
        assertThat(codeOf(() -> appointments.rangeView(MANAGER_USER, first, first.minusDays(1), doctor, "all"))).isEqualTo("bad_range");
        assertThat(codeOf(() -> appointments.rangeView(MANAGER_USER, null, first, doctor, "all"))).isEqualTo("date_required");
    }

    // ---- the confirmation in the lead's thread ----

    /** A conversation for the lead's contact, whose last message from the customer was at the given time */
    private void conversationFor(UUID contact, Instant lastInbound) {
        jdbc.update("INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, last_inbound_at, last_message_at) "
                + "VALUES (?, ?, ?, ?, ?)", TENANT, contact, MAIN_BRANCH, Timestamp.from(lastInbound), Timestamp.from(lastInbound));
    }

    @Test
    void aConfirmationInsideTheWindowIsSentAsTextAndStoredInTheThread() {
        tenantNumber(jdbc, "1000000000000001", true);
        when(whatsapp.sendText(any(), any(), any())).thenReturn("wamid.CONFIRM1");
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID lead = lead(jdbc, contact, null);
        conversationFor(contact, NOW.minus(Duration.ofHours(1)));

        UUID appt = as(() -> appointments.book(MANAGER_USER, new BookRequest(lead, doctor, at(8, 11, 0), null, true)));

        verify(whatsapp).sendText(any(), any(), argThat((String text) -> text.contains("booked for")));
        verify(whatsapp, never()).sendTemplate(any(), any(), any(), any(), any());
        assertThat(eventTypes(appt)).doesNotContain("NOTIFY_FAILED");
        String stored = jdbc.queryForObject("SELECT content_text FROM " + SCHEMA + ".messages "
                + "WHERE sender_type = 'bot' AND message_id = 'wamid.CONFIRM1'", String.class);
        assertThat(stored).contains("booked for");
    }

    @Test
    void aConfirmationOutsideTheWindowIsSentAsTheTemplateAndStoredInTheThread() {
        tenantNumber(jdbc, "1000000000000001", true);
        when(whatsapp.sendTemplate(any(), any(), any(), any(), any())).thenReturn("wamid.TEMPLATE1");
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID lead = lead(jdbc, contact, null);
        conversationFor(contact, NOW.minus(Duration.ofHours(30)));

        UUID appt = as(() -> appointments.book(MANAGER_USER, new BookRequest(lead, doctor, at(8, 11, 0), null, true)));

        verify(whatsapp).sendTemplate(any(), any(), eq("rn_appointment_confirmed"), any(), any());
        verify(whatsapp, never()).sendText(any(), any(), any());
        assertThat(eventTypes(appt)).doesNotContain("NOTIFY_FAILED");
        String type = jdbc.queryForObject("SELECT content_type FROM " + SCHEMA + ".messages "
                + "WHERE sender_type = 'bot' AND message_id = 'wamid.TEMPLATE1'", String.class);
        assertThat(type).isEqualTo("template");
    }

    /** The tenant's only number is on another WhatsApp Business Account, which has none of the booking templates */
    private void onlyANumberOnAnotherAccount() {
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_config");
        jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id, label) VALUES ('WHATSAPP', '1000000000000009', ?, 'test') "
                + "ON CONFLICT DO NOTHING", TENANT);
        jdbc.update("INSERT INTO " + SCHEMA + ".whatsapp_config (phone_number_id, is_default, waba_id, access_token_enc, updated_by) "
                + "VALUES ('1000000000000009', true, '200000000000099', 'test-token', ?)", MANAGER);
    }

    @Test
    void aNumberOnAnotherAccountStillConfirmsInsideTheWindowWithTheTenantsWording() {
        onlyANumberOnAnotherAccount();
        when(whatsapp.sendText(any(), any(), any())).thenReturn("wamid.OTHERWABA1");
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID lead = lead(jdbc, contact, null);
        conversationFor(contact, NOW.minus(Duration.ofMinutes(30)));

        UUID appt = as(() -> appointments.book(MANAGER_USER, new BookRequest(lead, doctor, at(8, 11, 0), null, true)));

        verify(whatsapp).sendText(eq("1000000000000009"), any(), argThat((String text) -> text.contains("booked for")));
        assertThat(eventTypes(appt)).doesNotContain("NOTIFY_FAILED");
    }

    @Test
    void aRescheduleWithNoTemplateAnywhereIsStillSentAsTextInsideTheWindow() {
        tenantNumber(jdbc, "1000000000000001", true);
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template WHERE name = 'rn_appointment_rescheduled'");
        when(whatsapp.sendText(any(), any(), any())).thenReturn("wamid.MOVED1");
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID lead = lead(jdbc, contact, null);
        conversationFor(contact, NOW.minus(Duration.ofHours(1)));
        UUID first = as(() -> appointments.book(MANAGER_USER, new BookRequest(lead, doctor, at(8, 11, 0), null, false)));

        UUID moved = as(() -> appointments.reschedule(MANAGER_USER, first, new RescheduleRequest(at(8, 12, 0), true)));

        verify(whatsapp).sendText(any(), any(), argThat((String text) -> text.contains("has been moved to")));
        assertThat(eventTypes(moved)).doesNotContain("NOTIFY_FAILED");
    }

    @Test
    void aRescheduleWithNoTemplateAnywhereFailsOutsideTheWindow() {
        tenantNumber(jdbc, "1000000000000001", true);
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template WHERE name = 'rn_appointment_rescheduled'");
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID lead = lead(jdbc, contact, null);
        conversationFor(contact, NOW.minus(Duration.ofHours(30)));
        UUID first = as(() -> appointments.book(MANAGER_USER, new BookRequest(lead, doctor, at(8, 11, 0), null, false)));

        UUID moved = as(() -> appointments.reschedule(MANAGER_USER, first, new RescheduleRequest(at(8, 12, 0), true)));

        verify(whatsapp, never()).sendText(any(), any(), any());
        assertThat(eventTypes(moved)).contains("NOTIFY_FAILED");
    }

    @Test
    void insideTheWindowTheTenantsOwnWordingIsSent() {
        tenantNumber(jdbc, "1000000000000001", true);
        asRun(() -> windowMessages.save(admin(), "CONFIRMATION", null, "Namaste {name}! {doctor} sees you on {when}. Ref {ref}."));
        when(whatsapp.sendText(any(), any(), any())).thenReturn("wamid.OWNWORDS1");
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID lead = lead(jdbc, contact, null);
        conversationFor(contact, NOW.minus(Duration.ofHours(1)));

        UUID appt = as(() -> appointments.book(MANAGER_USER, new BookRequest(lead, doctor, at(8, 11, 0), null, true)));

        verify(whatsapp).sendText(any(), any(), argThat((String text) -> text.startsWith("Namaste Test! ") && !text.contains("{")));
        verify(whatsapp, never()).sendTemplate(any(), any(), any(), any(), any());
        assertThat(eventTypes(appt)).doesNotContain("NOTIFY_FAILED");
    }

    @Test
    void aWindowMessageWithAnUnknownPlaceholderIsRefusedAndOnlyAdminsSave() {
        assertThat(codeOf(() -> windowMessages.save(admin(), "RESCHEDULED", null, "Hi {firstname}, moved to {when}."))).isEqualTo("placeholder_unknown");
        assertThat(codeOf(() -> windowMessages.save(MANAGER_USER, "RESCHEDULED", null, "Hi {name}."))).isNotNull();
        assertThat(codeOf(() -> windowMessages.save(admin(), "NOPE", null, "Hi {name}."))).isEqualTo("purpose_unknown");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".window_message", Integer.class)).isZero();
    }

    @Test
    void savingTheDefaultOrBlankGoesBackToTheBuiltInWording() {
        WindowMessages.Message saved = as(() -> windowMessages.save(admin(), "CANCELLED", null, "Sorry {name}, cancelled."));
        assertThat(saved.custom()).isTrue();
        WindowMessages.Message reset = as(() -> windowMessages.save(admin(), "CANCELLED", null, "  "));
        assertThat(reset.custom()).isFalse();
        assertThat(reset.body()).isEqualTo(reset.defaultBody());
        WindowMessages.Listing listing = as(() -> windowMessages.list(MANAGER_USER, null));
        assertThat(listing.messages()).hasSize(4);
        assertThat(listing.placeholders()).containsExactly("name", "doctor", "business", "when", "ref");
    }

    /** Books inside the window for a customer with this saved language and name, and returns the text WhatsApp was given */
    private String confirmationFor(String language, String name) {
        tenantNumber(jdbc, "1000000000000001", true);
        clearInvocations(whatsapp);
        when(whatsapp.sendText(any(), any(), any())).thenReturn("wamid." + UUID.randomUUID());
        UUID contact = contact(jdbc, nextPhone(), null);
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET language = ?, name = ? WHERE id = ?", language, name, contact);
        UUID lead = lead(jdbc, contact, null);
        conversationFor(contact, NOW.minus(Duration.ofHours(1)));
        UUID appt = as(() -> appointments.book(MANAGER_USER, new BookRequest(lead, doctor, at(8, 11, 0), null, true)));
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(whatsapp).sendText(any(), any(), text.capture());
        assertThat(eventTypes(appt)).doesNotContain("NOTIFY_FAILED");
        jdbc.update("UPDATE " + SCHEMA + ".appointment SET status = 'CANCELLED' WHERE id = ?", appt);
        return text.getValue();
    }

    @Test
    void insideTheWindowTheMessageIsInTheCustomersLanguage() {
        String hindi = confirmationFor("hi", "Asha Rao");
        assertThat(hindi).startsWith("नमस्ते Asha, ").contains("बुक हो गया है", "दिसंबर", "11:00 AM").doesNotContain("{", "Dec ");
        String nepali = confirmationFor("ne", "Asha Rao");
        assertThat(nepali).startsWith("नमस्ते Asha, ").contains("बुक भएको छ", "डिसेम्बर").doesNotContain("{");
        assertThat(confirmationFor("en", "Asha Rao")).startsWith("Hi Asha, ").contains("booked for", "Dec ");
        assertThat(confirmationFor(null, "Asha Rao")).as("no saved language").startsWith("Hi Asha, ");
        assertThat(confirmationFor("mr", "Asha Rao")).as("a language with no wording").startsWith("Hi Asha, ");
    }

    @Test
    void aCustomerWithoutANameIsGreetedWithoutAnEnglishWord() {
        assertThat(confirmationFor("hi", null)).startsWith("नमस्ते, ").doesNotContain("there");
        assertThat(confirmationFor("en", null)).startsWith("Hi there, ");
    }

    @Test
    void eachLanguageKeepsItsOwnWording() {
        asRun(() -> windowMessages.save(admin(), "CONFIRMATION", "hi", "{name} जी, {when} पर मिलते हैं।"));
        asRun(() -> windowMessages.save(admin(), "CONFIRMATION", "en", "See you {when}, {name}."));
        assertThat(confirmationFor("hi", "Asha Rao")).startsWith("Asha जी, ").endsWith("पर मिलते हैं।");
        assertThat(confirmationFor("en", "Asha Rao")).startsWith("See you ");
        assertThat(confirmationFor("ne", "Asha Rao")).as("still the built-in one").contains("बुक भएको छ");

        asRun(() -> windowMessages.save(admin(), "CONFIRMATION", "hi", ""));
        assertThat(as(() -> windowMessages.list(MANAGER_USER, "hi")).messages().get(0).custom()).isFalse();
        assertThat(as(() -> windowMessages.list(MANAGER_USER, "en")).messages().get(0).custom()).as("the English one stays").isTrue();
    }

    @Test
    void theCardReadsOneLanguageAndRefusesAnUnknownOne() {
        for (String language : List.of("en", "hi", "ne")) {
            WindowMessages.Listing listing = as(() -> windowMessages.list(MANAGER_USER, language));
            assertThat(listing.messages()).hasSize(4).allSatisfy(m -> {
                assertThat(m.body()).contains("{name}", "{doctor}", "{business}", "{when}");
                assertThat(m.custom()).isFalse();
            });
        }
        assertThat(as(() -> windowMessages.list(MANAGER_USER, "hi")).samples().get("when")).isEqualTo("5 दिसंबर 2026, 10:30 AM");
        assertThat(as(() -> windowMessages.list(MANAGER_USER, null)).samples().get("when")).isEqualTo("5 Dec 2026, 10:30 AM");
        assertThat(codeOf(() -> windowMessages.list(MANAGER_USER, "fr"))).isEqualTo("language_unknown");
        assertThat(codeOf(() -> windowMessages.save(admin(), "CANCELLED", "fr", "x"))).isEqualTo("language_unknown");
    }

    @Test
    void anAdminChoosesTheLanguagesAndEnglishAlwaysStays() {
        WindowMessages.Languages before = as(() -> windowMessages.languages(MANAGER_USER));
        assertThat(before.chosen()).as("nothing chosen yet").containsExactly("en", "hi", "ne");
        assertThat(before.available()).contains("gu", "ta").startsWith("en");

        assertThat(as(() -> windowMessages.saveLanguages(admin(), List.of("gu", "hi"))).chosen()).containsExactly("en", "hi", "gu");
        assertThat(as(() -> windowMessages.saveLanguages(admin(), List.of())).chosen()).containsExactly("en");
        assertThat(codeOf(() -> windowMessages.saveLanguages(admin(), List.of("fr")))).isEqualTo("language_unknown");
        assertThat(codeOf(() -> windowMessages.saveLanguages(admin(), null))).isEqualTo("languages_required");
        assertThat(codeOf(() -> windowMessages.saveLanguages(MANAGER_USER, List.of("hi")))).isNotNull();
        assertThat(as(() -> windowMessages.languages(MANAGER_USER)).chosen()).as("refused changes save nothing").containsExactly("en");
    }

    @Test
    void anAddedLanguageSendsTheEnglishMessageUntilItIsWritten() {
        asRun(() -> windowMessages.saveLanguages(admin(), List.of("hi", "gu")));
        asRun(() -> windowMessages.save(admin(), "CONFIRMATION", "en", "See you {when}, {name}."));
        assertThat(as(() -> windowMessages.list(MANAGER_USER, "gu")).messages().get(0)).satisfies(m -> {
            assertThat(m.written()).isFalse();
            assertThat(m.body()).as("the tenant's own English").isEqualTo("See you {when}, {name}.");
            assertThat(m.defaultBody()).isEmpty();
        });
        assertThat(confirmationFor("gu", null)).startsWith("See you ").endsWith(", there.").contains("Dec ");

        asRun(() -> windowMessages.save(admin(), "CONFIRMATION", "gu", "નમસ્તે {name}, {when}"));
        assertThat(confirmationFor("gu", "Asha Rao")).startsWith("નમસ્તે Asha, ");
        assertThat(as(() -> windowMessages.save(admin(), "CONFIRMATION", "gu", "")).written()).as("cleared again").isFalse();
    }

    @Test
    void aLanguageTakenOffSendsEnglishAndKeepsItsWordingForLater() {
        asRun(() -> windowMessages.save(admin(), "CONFIRMATION", "hi", "{name} जी, {when}"));
        asRun(() -> windowMessages.saveLanguages(admin(), List.of("ne")));
        assertThat(confirmationFor("hi", "Asha Rao")).startsWith("Hi Asha, ");
        assertThat(codeOf(() -> windowMessages.save(admin(), "CONFIRMATION", "hi", "x"))).isEqualTo("language_off");

        asRun(() -> windowMessages.saveLanguages(admin(), List.of("hi", "ne")));
        assertThat(confirmationFor("hi", "Asha Rao")).startsWith("Asha जी, ");
    }

    @Test
    void aMessageThatCannotBeSentLeavesTheVisitSavedAndTellsTheCaller() {
        when(whatsapp.sendText(any(), any(), any())).thenThrow(new RuntimeException("Meta refused it"));
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID lead = lead(jdbc, contact, null);
        conversationFor(contact, NOW.minus(Duration.ofHours(1)));
        Principal manager = () -> jdbc.queryForObject("SELECT email FROM common.users WHERE id = ?", String.class, MANAGER);

        var booked = as(() -> controller.book(new BookRequest(lead, doctor, at(8, 11, 0), null, true), manager));
        UUID first = (UUID) booked.getBody().get("id");
        assertThat(booked.getBody()).containsEntry("notifyFailed", true);
        assertThat(status(first)).isEqualTo("BOOKED");

        var moved = as(() -> controller.reschedule(first, new RescheduleRequest(at(8, 12, 0), true), manager));
        UUID second = (UUID) moved.getBody().get("id");
        assertThat(moved.getBody()).containsEntry("notifyFailed", true);

        var cancelled = as(() -> controller.changeStatus(second, new StatusRequest("CANCELLED", null, null, true), manager));
        assertThat(cancelled.getStatusCode().value()).isEqualTo(200);
        assertThat(cancelled.getBody()).containsEntry("notifyFailed", true);
        assertThat(status(second)).isEqualTo("CANCELLED");
    }

    @Test
    void aVisitWhoseMessageWentOrWasNotAskedForReportsNoFailure() {
        when(whatsapp.sendText(any(), any(), any())).thenReturn("wamid.SENT1", "wamid.SENT2");
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID lead = lead(jdbc, contact, null);
        conversationFor(contact, NOW.minus(Duration.ofHours(1)));
        Principal manager = () -> jdbc.queryForObject("SELECT email FROM common.users WHERE id = ?", String.class, MANAGER);

        var booked = as(() -> controller.book(new BookRequest(lead, doctor, at(8, 11, 0), null, true), manager));
        assertThat(booked.getBody()).containsEntry("notifyFailed", false);

        var cancelled = as(() -> controller.changeStatus((UUID) booked.getBody().get("id"),
                new StatusRequest("CANCELLED", null, null, true), manager));
        assertThat(cancelled.getStatusCode().value()).isEqualTo(204);

        var quiet = as(() -> controller.book(new BookRequest(lead, doctor, at(8, 12, 0), null, false), manager));
        assertThat(quiet.getBody()).containsEntry("notifyFailed", false);
    }

    @Test
    void aNumberOnAnotherAccountCannotSendTheTemplateOutsideTheWindow() {
        onlyANumberOnAnotherAccount();
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID lead = lead(jdbc, contact, null);
        conversationFor(contact, NOW.minus(Duration.ofHours(30)));

        UUID appt = as(() -> appointments.book(MANAGER_USER, new BookRequest(lead, doctor, at(8, 11, 0), null, true)));

        verify(whatsapp, never()).sendTemplate(any(), any(), any(), any(), any());
        verify(whatsapp, never()).sendText(any(), any(), any());
        assertThat(eventTypes(appt)).contains("NOTIFY_FAILED");
    }

    /** The same four variables the default confirmation template has: name, doctor, date and time, reference */
    private static final String CONFIRMATION_VARIABLES = "[{\"index\":1,\"source\":\"CUSTOMER_FIRST_NAME\",\"example\":\"Asha\"},"
            + "{\"index\":2,\"source\":\"DOCTOR\",\"example\":\"Dr Mehta\"},"
            + "{\"index\":3,\"source\":\"APPOINTMENT_DATETIME\",\"example\":\"5 Dec 2026, 10:30 AM\"},"
            + "{\"index\":4,\"source\":\"APPOINTMENT_REF\",\"example\":\"3F9A1C2B\"}]";

    private UserRef admin() {
        return new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'admin@test'", UUID.class), "ADMIN");
    }

    @Test
    void aConfirmationUsesTheTemplateNameTheTenantBound() {
        approvedTemplate("clinic_booked", "Hi {{1}}, your appointment with {{2}} is booked for {{3}} ({{4}}).", CONFIRMATION_VARIABLES);
        asRun(() -> bindings.save(admin(), "BOOKING_CONFIRMATION", "clinic_booked"));
        when(whatsapp.sendTemplate(any(), any(), any(), any(), any())).thenReturn("wamid.OWN1");
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID lead = lead(jdbc, contact, null);
        conversationFor(contact, NOW.minus(Duration.ofHours(30)));

        UUID appt = as(() -> appointments.book(MANAGER_USER, new BookRequest(lead, doctor, at(8, 11, 0), null, true)));

        verify(whatsapp).sendTemplate(any(), any(), eq("clinic_booked"), any(), any());
        verify(whatsapp, never()).sendTemplate(any(), any(), eq("rn_appointment_confirmed"), any(), any());
        assertThat(eventTypes(appt)).doesNotContain("NOTIFY_FAILED");
    }

    @Test
    void withNoTemplateChosenTheMessageIsTextInsideTheWindowAndReportedOutsideIt() {
        tenantNumber(jdbc, "1000000000000001", true);
        jdbc.update("DELETE FROM " + SCHEMA + ".template_binding");
        when(whatsapp.sendText(any(), any(), any())).thenReturn("wamid.NONAME1");
        UUID inside = contact(jdbc, nextPhone(), null);
        UUID insideLead = lead(jdbc, inside, null);
        conversationFor(inside, NOW.minus(Duration.ofMinutes(30)));
        UUID outside = contact(jdbc, nextPhone(), null);
        UUID outsideLead = lead(jdbc, outside, null);
        conversationFor(outside, NOW.minus(Duration.ofHours(30)));

        UUID told = as(() -> appointments.book(MANAGER_USER, new BookRequest(insideLead, doctor, at(8, 11, 0), null, true)));
        UUID notTold = as(() -> appointments.book(MANAGER_USER, new BookRequest(outsideLead, doctor, at(8, 12, 0), null, true)));

        assertThat(eventTypes(told)).doesNotContain("NOTIFY_FAILED");
        verify(whatsapp, never()).sendTemplate(any(), any(), any(), any(), any());
        assertThat(jdbc.queryForObject("SELECT string_agg(coalesce(note, ''), ' ') FROM " + SCHEMA
                + ".appointment_event WHERE appointment_id = ? AND type = 'NOTIFY_FAILED'", String.class, notTold))
                .contains("confirmation message: no template is chosen");
    }

    @Test
    void aBoundNameThatIsNotApprovedInTheAccountIsReportedNotSent() {
        asRun(() -> bindings.save(admin(), "BOOKING_CONFIRMATION", "not_in_this_account"));
        UUID contact = contact(jdbc, nextPhone(), null);
        UUID lead = lead(jdbc, contact, null);
        conversationFor(contact, NOW.minus(Duration.ofHours(30)));

        UUID appt = as(() -> appointments.book(MANAGER_USER, new BookRequest(lead, doctor, at(8, 11, 0), null, true)));

        verify(whatsapp, never()).sendTemplate(any(), any(), any(), any(), any());
        assertThat(eventTypes(appt)).contains("NOTIFY_FAILED");
        assertThat(jdbc.queryForObject("SELECT string_agg(coalesce(note, ''), ' ') FROM " + SCHEMA
                + ".appointment_event WHERE appointment_id = ? AND type = 'NOTIFY_FAILED'", String.class, appt)).contains("not_in_this_account");
    }

    /**
     * The approved booking templates on the test WABA, with their variables set as an admin would set them. The body
     * text is what a customer reads inside the 24-hour window.
     */
    private void approvedBookingTemplates() {
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template");
        jdbc.update("DELETE FROM " + SCHEMA + ".template_binding");
        jdbc.update("INSERT INTO " + SCHEMA + ".template_binding (purpose, template_name, updated_by) VALUES "
                + "('BOOKING_CONFIRMATION', 'rn_appointment_confirmed', ?), ('BOOKING_RESCHEDULED', 'rn_appointment_rescheduled', ?), "
                + "('BOOKING_REMINDER', 'appointment_reminder', ?), ('BOOKING_CANCELLED', 'appointment_cancelled', ?)",
                MANAGER, MANAGER, MANAGER, MANAGER);
        approvedTemplate("rn_appointment_confirmed", "Hi {{1}}, your appointment with {{2}} is booked for {{3}} ({{4}}).",
                "[{\"index\":1,\"source\":\"CUSTOMER_FIRST_NAME\",\"example\":\"Asha\"},"
                        + "{\"index\":2,\"source\":\"DOCTOR\",\"example\":\"Dr Mehta\"},"
                        + "{\"index\":3,\"source\":\"APPOINTMENT_DATETIME\",\"example\":\"5 Dec 2026, 10:30 AM\"},"
                        + "{\"index\":4,\"source\":\"APPOINTMENT_REF\",\"example\":\"3F9A1C2B\"}]");
        approvedTemplate("rn_appointment_rescheduled", "Hi {{1}}, your appointment is moved to {{2}}, with {{3}}.",
                "[{\"index\":1,\"source\":\"CUSTOMER_FIRST_NAME\",\"example\":\"Asha\"},"
                        + "{\"index\":2,\"source\":\"APPOINTMENT_DATETIME\",\"example\":\"5 Dec 2026, 10:30 AM\"},"
                        + "{\"index\":3,\"source\":\"DOCTOR\",\"example\":\"Dr Mehta\"}]");
        approvedTemplate("appointment_reminder", "Hi {{1}}, a reminder of your appointment with {{2}} on {{3}}.",
                "[{\"index\":1,\"source\":\"CUSTOMER_FIRST_NAME\",\"example\":\"Asha\"},"
                        + "{\"index\":2,\"source\":\"DOCTOR\",\"example\":\"Dr Mehta\"},"
                        + "{\"index\":3,\"source\":\"APPOINTMENT_DATETIME\",\"example\":\"5 Dec 2026, 10:30 AM\"}]");
        approvedTemplate("appointment_cancelled", "Hi {{1}}, your appointment with {{2}} on {{3}} is cancelled.",
                "[{\"index\":1,\"source\":\"CUSTOMER_FIRST_NAME\",\"example\":\"Asha\"},"
                        + "{\"index\":2,\"source\":\"DOCTOR\",\"example\":\"Dr Mehta\"},"
                        + "{\"index\":3,\"source\":\"APPOINTMENT_DATETIME\",\"example\":\"5 Dec 2026, 10:30 AM\"}]");
    }

    private void approvedTemplate(String name, String body, String variables) {
        jdbc.update("INSERT INTO " + SCHEMA + ".whatsapp_template (tenant_id, waba_id, meta_id, name, language, category, body, variables, status, enabled) "
                + "VALUES (?, '200000000000001', ?, ?, 'en', 'UTILITY', ?, CAST(? AS jsonb), 'APPROVED', true)",
                TENANT, "meta-" + name, name, body, variables);
    }
}
