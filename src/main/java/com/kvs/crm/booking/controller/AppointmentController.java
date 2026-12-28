package com.kvs.crm.booking.controller;

import com.kvs.crm.booking.service.AppointmentService;
import com.kvs.crm.booking.service.AppointmentService.BookRequest;
import com.kvs.crm.booking.service.AppointmentService.RescheduleRequest;
import com.kvs.crm.booking.service.AppointmentService.StatusRequest;
import com.kvs.crm.booking.service.SlotService;
import com.kvs.crm.web.ApiException;
import com.kvs.crm.web.CurrentUser;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Free slots, the day view, and booking, rescheduling and outcomes. Reps reach only their own leads. */
@RestController
@RequestMapping("/api/v1/booking")
public class AppointmentController {

    private final AppointmentService appointments;
    private final SlotService slots;
    private final CurrentUser currentUser;

    public AppointmentController(AppointmentService appointments, SlotService slots, CurrentUser currentUser) {
        this.appointments = appointments;
        this.slots = slots;
        this.currentUser = currentUser;
    }

    @GetMapping("/slots")
    public ResponseEntity<Map<String, Object>> slots(@RequestParam UUID doctorId,
                                                     @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                                     @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        SlotService.FreeSlots free = slots.free(doctorId, from, to);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("slots", free.slots().stream()
                .map(s -> Map.of("startAt", s.startAt(), "endAt", s.endAt())).toList());
        Map<String, Integer> counts = new LinkedHashMap<>();
        free.countByDay().forEach((day, n) -> counts.put(day.toString(), n));
        out.put("countByDay", counts);
        return ResponseEntity.ok(out);
    }

    /**
     * One day ({@code date}), or the days {@code from} to {@code to}, both included (at most 42, for the week and month
     * views). Either form returns the same rows; old apps send only {@code date}.
     */
    @GetMapping("/appointments")
    public ResponseEntity<List<Map<String, Object>>> dayView(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                                            @RequestParam(required = false) UUID doctorId,
                                                            @RequestParam(required = false) String scope, Principal principal) {
        if (date != null && (from != null || to != null)) {
            throw ApiException.badRequest("bad_range", "Give a date, or from and to, not both");
        }
        LocalDate first = date != null ? date : from;
        LocalDate last = date != null ? date : to;
        return ResponseEntity.ok(appointments.rangeView(currentUser.require(principal), first, last, doctorId, scope));
    }

    @GetMapping("/leads/{dealId}/appointments")
    public ResponseEntity<List<Map<String, Object>>> forLead(@PathVariable UUID dealId, Principal principal) {
        return ResponseEntity.ok(appointments.forDeal(currentUser.require(principal), dealId));
    }

    @PostMapping("/appointments")
    public ResponseEntity<Map<String, Object>> book(@RequestBody BookRequest body, Principal principal) {
        UUID id = appointments.book(currentUser.require(principal), body);
        return saved(id);
    }

    @PostMapping("/appointments/{id}/reschedule")
    public ResponseEntity<Map<String, Object>> reschedule(@PathVariable UUID id, @RequestBody RescheduleRequest body,
                                                          Principal principal) {
        UUID newId = appointments.reschedule(currentUser.require(principal), id, body);
        return saved(newId);
    }

    /** 204, or 200 with {@code notifyFailed} when the customer was to be told of a cancellation and was not */
    @PatchMapping("/appointments/{id}")
    public ResponseEntity<Map<String, Object>> changeStatus(@PathVariable UUID id, @RequestBody StatusRequest body,
                                                            Principal principal) {
        boolean notTold = appointments.changeStatus(currentUser.require(principal), id, body);
        return notTold ? ResponseEntity.ok(Map.of("notifyFailed", true)) : ResponseEntity.noContent().build();
    }

    /** A booked or moved appointment. {@code notifyFailed}: it is saved, but the WhatsApp message could not be sent. */
    private ResponseEntity<Map<String, Object>> saved(UUID id) {
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", id, "notifyFailed", appointments.notifyFailed(id)));
    }
}
