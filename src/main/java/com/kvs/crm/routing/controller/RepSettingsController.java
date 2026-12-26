package com.kvs.crm.routing.controller;

import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.routing.service.NumberTeam;
import com.kvs.crm.routing.service.RepSettingsService;
import com.kvs.crm.routing.service.RepSettingsService.Shift;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** A manager's view of a rep's shifts and skills, and the skill list to pick from. Managers only. */
@RestController
@RequestMapping("/api/v1/routing")
public class RepSettingsController {

    public record ShiftsRequest(List<Shift> shifts) {
    }

    public record SkillsRequest(List<UUID> skillIds) {
    }

    public record DoctorsRequest(List<UUID> doctorIds) {
    }

    /** Numbers as GET /routing/numbers names them: a WhatsApp phone_number_id, or an ExoPhone with its "+" */
    public record NumbersRequest(List<String> numbers) {
    }

    private final RepSettingsService settings;
    private final NumberTeam numbers;
    private final UserAdminService users;
    private final CurrentUser currentUser;

    public RepSettingsController(RepSettingsService settings, NumberTeam numbers, UserAdminService users, CurrentUser currentUser) {
        this.settings = settings;
        this.numbers = numbers;
        this.users = users;
        this.currentUser = currentUser;
    }

    @GetMapping("/skills")
    public ResponseEntity<List<Map<String, Object>>> skills(Principal principal) {
        return ResponseEntity.ok(settings.skillCatalogue(currentUser.require(principal)));
    }

    @GetMapping("/doctors")
    public ResponseEntity<List<Map<String, Object>>> doctors(Principal principal) {
        return ResponseEntity.ok(settings.doctorCatalogue(currentUser.require(principal)));
    }

    /** The tenant's numbers and who answers each (docs/plans/35-number-routing.md). No rep: open to every rep. */
    @GetMapping("/numbers")
    public ResponseEntity<List<NumberTeam.NumberRow>> numbers(Principal principal) {
        return ResponseEntity.ok(numbers.list(currentUser.require(principal)));
    }

    /** Replaces the numbers a rep answers: their new leads come from these */
    @PutMapping("/reps/{userId}/numbers")
    public ResponseEntity<Void> numbers(@PathVariable UUID userId, @RequestBody NumbersRequest body, Principal principal) {
        users.setNumbers(currentUser.require(principal), userId, body.numbers());
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/reps/{userId}/doctors")
    public ResponseEntity<Void> doctors(@PathVariable UUID userId, @RequestBody DoctorsRequest body, Principal principal) {
        settings.replaceDoctors(currentUser.require(principal), userId, body.doctorIds());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/reps/{userId}/settings")
    public ResponseEntity<Map<String, Object>> settings(@PathVariable UUID userId, Principal principal) {
        return ResponseEntity.ok(settings.settings(currentUser.require(principal), userId));
    }

    @PutMapping("/reps/{userId}/shifts")
    public ResponseEntity<Void> shifts(@PathVariable UUID userId, @RequestBody ShiftsRequest body, Principal principal) {
        settings.replaceShifts(currentUser.require(principal), userId, body.shifts());
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/reps/{userId}/skills")
    public ResponseEntity<Void> skills(@PathVariable UUID userId, @RequestBody SkillsRequest body, Principal principal) {
        settings.replaceSkills(currentUser.require(principal), userId, body.skillIds());
        return ResponseEntity.noContent().build();
    }
}
