package com.kvs.crm.auth.controller;

import com.kvs.crm.auth.mobile.MobileAuthService;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.SessionGuard;
import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.auth.service.UserAdminService.NewUser;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.web.CurrentUser;
import com.kvs.crm.web.PublicUrls;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Adding users, temporary passwords, resets and deactivation (plan 12), and a user's own password change. A temporary
 * password is returned once, to the manager who asked; it is never stored in clear or logged.
 */
@RestController
public class UserAdminController {

    public record AddUserRequest(String name, String email, String phone, String role, Integer maxActiveLeads,
                                 Integer maxNewPerHour, String weight, List<UUID> branchIds, List<String> numbers,
                                 Boolean keepTakingLeads) {
    }

    public record PasswordChangeRequest(String currentPassword, String newPassword) {
    }

    /** moveLeadsToMe: an admin who takes leads gets the open leads of a rep being deactivated (docs/plans/43, §6) */
    public record ActiveRequest(boolean active, Boolean moveLeadsToMe) {
    }

    private final UserAdminService users;
    private final AuthService auth;
    private final MobileAuthService mobile;
    private final CurrentUser currentUser;
    private final PublicUrls urls;

    public UserAdminController(UserAdminService users, AuthService auth, MobileAuthService mobile, CurrentUser currentUser, PublicUrls urls) {
        this.users = users;
        this.auth = auth;
        this.mobile = mobile;
        this.currentUser = currentUser;
        this.urls = urls;
    }

    @PostMapping("/api/v1/users")
    public ResponseEntity<Object> addUser(@RequestBody AddUserRequest body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        NewUser added = users.addUser(caller, body.name(), body.email(), body.phone(), body.role(),
                body.maxActiveLeads() == null ? 30 : body.maxActiveLeads(),
                body.maxNewPerHour() == null ? 8 : body.maxNewPerHour(),
                body.weight(), body.branchIds(), body.numbers(), body.keepTakingLeads());
        // The tenant's own sign-in address goes with the one-time password, so it can be given to the new person (plan 25)
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("userId", added.userId());
        answer.put("temporaryPassword", added.temporaryPassword());
        answer.put("signInAddress", TenantContext.current().map(urls::appOrigin).orElse(null));
        return ResponseEntity.status(201).body(answer);
    }

    @PostMapping("/api/v1/users/{userId}/reset-password")
    public ResponseEntity<Object> resetPassword(@PathVariable UUID userId, Principal principal) {
        UserRef caller = currentUser.require(principal);
        return ResponseEntity.ok(Map.of("temporaryPassword", users.resetPassword(caller, userId)));
    }

    public record DetailsRequest(String name, String phone) {
    }

    /** A rep's or manager's name and phone. The email is the sign-in name and stays as it is. */
    @PutMapping("/api/v1/users/{userId}")
    public ResponseEntity<Void> updateDetails(@PathVariable UUID userId, @RequestBody DetailsRequest body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        users.updateDetails(caller, userId, body.name(), body.phone());
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/api/v1/users/{userId}/active")
    public ResponseEntity<Void> setActive(@PathVariable UUID userId, @RequestBody ActiveRequest body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        users.setActive(caller, userId, body.active(), Boolean.TRUE.equals(body.moveLeadsToMe()));
        return ResponseEntity.noContent().build();
    }

    /**
     * Changes the caller's own password. Every other session ends, so this returns a fresh token for this one, the same
     * shape as sign-in. The mobile app gets its own shape, with a new refresh token.
     */
    @PostMapping("/api/v1/auth/password")
    public ResponseEntity<Object> changeOwnPassword(@RequestBody PasswordChangeRequest body, Principal principal, HttpServletRequest request) {
        UserRef caller = currentUser.require(principal);
        UUID mobileSession = SessionGuard.mobileSession(request);
        users.changeOwnPassword(caller, body.currentPassword(), body.newPassword(), mobileSession);
        if (mobileSession != null) {
            return ResponseEntity.ok(mobile.afterPasswordChange(mobileSession));
        }
        AuthService.Session session = auth.refresh(caller);
        return ResponseEntity.ok(Map.of(
                "accessToken", session.accessToken(),
                "expiresAt", session.expiresAt().toString(),
                "user", session.user()));
    }
}
