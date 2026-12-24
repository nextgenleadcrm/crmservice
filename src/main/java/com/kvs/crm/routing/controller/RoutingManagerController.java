package com.kvs.crm.routing.controller;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.ManualAssignService;
import com.kvs.crm.routing.service.TeamBoard;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.kvs.crm.web.ApiException;

import java.math.BigDecimal;
import java.security.Principal;
import java.time.Clock;
import java.util.Set;
import java.util.UUID;

/** The team board and a rep's capacity settings (managers), and manual reassignment (managers, and a rep for their own lead) */
@RestController
@RequestMapping("/api/v1/routing")
public class RoutingManagerController {

    public record AssignRequest(UUID userId, String note) {
    }

    public record CapacityRequest(Integer maxActiveLeads, Integer maxNewPerHour, String weight) {
    }

    private static final Set<String> PICKER_FIELDS = Set.of("userId", "name", "role", "status", "inShift", "activeLeads", "capacity", "load");

    private final TeamBoard team;
    private final ManualAssignService assigns;
    private final CurrentUser currentUser;
    private final LeadAccess access;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public RoutingManagerController(TeamBoard team, ManualAssignService assigns, CurrentUser currentUser,
                                    LeadAccess access, JdbcTemplate jdbc, Clock clock) {
        this.team = team;
        this.assigns = assigns;
        this.currentUser = currentUser;
        this.access = access;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @GetMapping("/team")
    public ResponseEntity<Object> team(Principal principal) {
        UserRef caller = currentUser.require(principal);
        access.requireManager(caller);
        return ResponseEntity.ok(team.board(clock.instant()));
    }

    /** The managers, listed under the reps on the Team page. Only an admin may change them, so only an admin gets their contact. */
    @GetMapping("/managers")
    public ResponseEntity<Object> managers(Principal principal) {
        UserRef caller = currentUser.require(principal);
        access.requireManager(caller);
        return ResponseEntity.ok(team.managers(caller.isAdmin()));
    }

    /** Who a lead can go to. A rep gets what the picker shows of each person, not the rest of the team board. */
    @GetMapping("/assignees")
    public ResponseEntity<Object> assignees(Principal principal) {
        UserRef caller = currentUser.require(principal);
        var people = team.assignees(clock.instant());
        if (!caller.isManager()) {
            people.forEach(p -> p.keySet().retainAll(PICKER_FIELDS));
        }
        return ResponseEntity.ok(people);
    }

    @PostMapping("/leads/{id}/assign")
    public ResponseEntity<Void> assign(@PathVariable UUID id, @RequestBody AssignRequest body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        assigns.reassign(caller, id, body.userId(), body.note(), clock.instant());
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/reps/{userId}")
    public ResponseEntity<Void> capacity(@PathVariable UUID userId, @RequestBody CapacityRequest body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        access.requireManager(caller);
        if ((body.maxActiveLeads() != null && body.maxActiveLeads() < 1) || (body.maxNewPerHour() != null && body.maxNewPerHour() < 1)) {
            throw ApiException.badRequest("bad_capacity", "Limits must be at least 1");
        }
        if (body.weight() != null && !validWeight(body.weight())) {
            throw ApiException.badRequest("bad_capacity", "Weight must be above 0 and at most 2");
        }
        int updated = jdbc.update(
                "UPDATE rep_profile SET max_active_leads = COALESCE(?, max_active_leads), "
                        + "max_new_per_hour = COALESCE(?, max_new_per_hour), weight = COALESCE(?::numeric, weight) WHERE user_id = ?",
                body.maxActiveLeads(), body.maxNewPerHour(), body.weight(), userId);
        return updated == 0 ? ResponseEntity.notFound().build() : ResponseEntity.noContent().build();
    }

    private static boolean validWeight(String weight) {
        try {
            BigDecimal w = new BigDecimal(weight);
            return w.signum() > 0 && w.compareTo(new BigDecimal("2")) <= 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
