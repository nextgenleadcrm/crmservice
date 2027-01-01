package com.kvs.crm.routing.controller;

import com.kvs.crm.auth.service.SessionGuard;
import com.kvs.crm.auth.service.UserDirectory;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.PresenceService;
import com.kvs.crm.routing.service.RepAvailability;
import com.kvs.crm.web.ApiException;
import com.kvs.crm.web.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/routing/me")
public class PresenceController {

    public record StatusRequest(String status) {
    }

    public record AvailableRequest(Boolean on) {
    }

    public record TakesLeadsRequest(Boolean on) {
    }

    private final PresenceService presence;
    private final RepAvailability availability;
    private final UserDirectory users;
    private final CurrentUser currentUser;
    private final Clock clock;

    public PresenceController(PresenceService presence, RepAvailability availability, UserDirectory users, CurrentUser currentUser, Clock clock) {
        this.presence = presence;
        this.availability = availability;
        this.users = users;
        this.currentUser = currentUser;
        this.clock = clock;
    }

    /**
     * An admin's "I also take leads" (docs/plans/43-single-admin.md, §6): the admin is in the pool beside the reps. Only an admin,
     * and only for themselves. Answers with the caller's own routing fields, as GET /routing/me does.
     */
    @PutMapping("/takes-leads")
    public Map<String, Object> setTakesLeads(@RequestBody TakesLeadsRequest body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        if (body.on() == null) {
            throw ApiException.badRequest("bad_request", "on must be true or false");
        }
        presence.setLeadSwitch(caller, body.on(), clock.instant());
        return presence.me(caller.id(), clock.instant());
    }

    /** The mobile app's "Keep getting leads when the app is closed" (docs/plans/32-mobile-app.md, §5.2) */
    @PutMapping("/available")
    public Map<String, Object> setAvailable(@RequestBody AvailableRequest body, Principal principal, HttpServletRequest request) {
        UserRef caller = currentUser.require(principal);
        if (body.on() == null) {
            throw ApiException.badRequest("bad_request", "on must be true or false");
        }
        Instant until = null;
        if (body.on()) {
            until = availability.turnOn(caller, SessionGuard.mobileSession(request), clock.instant());
        } else {
            availability.turnOff(caller.id(), clock.instant());
        }
        Map<String, Object> out = new HashMap<>(); // Map.of refuses the null
        out.put("availableUntil", until == null ? null : until.toString());
        return out;
    }

    @PutMapping("/status")
    public ResponseEntity<Object> setStatus(@RequestBody StatusRequest request, Principal principal) {
        var caller = users.byEmail(principal == null ? null : principal.getName());
        if (caller.isEmpty()) {
            return ResponseEntity.status(403).body(Map.of("error", "unknown_user"));
        }
        try {
            presence.setStatus(caller.get().id(), request == null ? null : request.status(), clock.instant());
            return ResponseEntity.noContent().build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        }
    }

    /** The browser's heartbeat: active = the rep used the app in the last few minutes. Missing body counts as active. */
    public record HeartbeatRequest(Boolean active) {
    }

    @PostMapping("/heartbeat")
    public ResponseEntity<Void> heartbeat(@RequestBody(required = false) HeartbeatRequest request, Principal principal) {
        var caller = users.byEmail(principal == null ? null : principal.getName());
        if (caller.isEmpty()) {
            return ResponseEntity.status(403).build();
        }
        boolean active = request == null || request.active() == null || request.active();
        presence.heartbeat(caller.get().id(), active, clock.instant());
        return ResponseEntity.noContent().build();
    }
    @GetMapping
    public ResponseEntity<Object> me(Principal principal) {
        var caller = users.byEmail(principal == null ? null : principal.getName());
        if (caller.isEmpty()) {
            return ResponseEntity.status(403).body(java.util.Map.of("error", "unknown_user"));
        }
        return ResponseEntity.ok(presence.me(caller.get().id(), clock.instant()));
    }
}
