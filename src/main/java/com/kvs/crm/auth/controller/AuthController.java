package com.kvs.crm.auth.controller;

import com.kvs.crm.auth.mobile.MobileAuthService;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.PasswordRecoveryService;
import com.kvs.crm.auth.service.SessionGuard;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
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
import java.util.Map;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    public record LoginRequest(String email, String password) {
    }

    /** platform is ANDROID or IOS from the mobile app, which has one address for every tenant. The web app leaves it out. */
    public record RecoveryRequest(String identifier, String platform) {
    }

    public record RecoveryConfirm(String identifier, String otp, String newPassword, String platform) {
    }

    private final AuthService auth;
    private final PasswordRecoveryService recovery;
    private final CurrentUser currentUser;

    public AuthController(AuthService auth, PasswordRecoveryService recovery, CurrentUser currentUser) {
        this.auth = auth;
        this.recovery = recovery;
        this.currentUser = currentUser;
    }

    /**
     * Public (plan 12, Phase 3): sends a 6-digit code on WhatsApp to the account's phone. The same answer whether or not an
     * account matches.
     */
    @PostMapping("/password-recovery/request")
    public ResponseEntity<Map<String, String>> requestRecoveryCode(@RequestBody(required = false) RecoveryRequest body,
                                                                   HttpServletRequest request) {
        recovery.request(body == null ? null : body.identifier(), request.getServerName(),
                body != null && MobileAuthService.isApp(body.platform()));
        return ResponseEntity.accepted().body(Map.of("message", PasswordRecoveryService.REQUEST_ANSWER));
    }

    /** Public: the code and a new password. Ends the user's other sessions. */
    @PostMapping("/password-recovery/confirm")
    public ResponseEntity<Void> confirmRecovery(@RequestBody(required = false) RecoveryConfirm body,
                                                HttpServletRequest request) {
        if (body == null) {
            return ResponseEntity.badRequest().build();
        }
        recovery.confirm(body.identifier(), body.otp(), body.newPassword(), request.getServerName(),
                MobileAuthService.isApp(body.platform()));
        return ResponseEntity.noContent().build();
    }

    /** Public: email and password in, a 30-minute token out */
    @PostMapping("/login")
    public ResponseEntity<Object> login(@RequestBody LoginRequest body, HttpServletRequest request) {
        if (body == null || body.email() == null || body.password() == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "email_and_password_required"));
        }
        AuthService.Session session = auth.login(body.email(), body.password(), request.getServerName());
        return ResponseEntity.ok(Map.of(
                "accessToken", session.accessToken(),
                "expiresAt", session.expiresAt().toString(),
                "user", session.user()));
    }

    /** A fresh token while the user is active, so the web app keeps the session during the day */
    @PostMapping("/refresh")
    public ResponseEntity<Object> refresh(Principal principal, HttpServletRequest request) {
        UserRef caller = currentUser.require(principal);
        if (SessionGuard.mobileSession(request) != null) {
            // A web token would outlive the phone's session: the app renews its own with its refresh token
            throw ApiException.badRequest("mobile_session", "The mobile app renews its session at /auth/mobile/refresh");
        }
        AuthService.Session session = auth.refresh(caller);
        return ResponseEntity.ok(Map.of(
                "accessToken", session.accessToken(),
                "expiresAt", session.expiresAt().toString(),
                "user", session.user()));
    }

    @GetMapping("/me")
    public ResponseEntity<Object> me(Principal principal) {
        UserRef caller = currentUser.require(principal);
        return ResponseEntity.ok(auth.me(caller));
    }

    public record ThemeRequest(String theme) {
    }

    /** Your own theme (docs/plans/13-themes.md): system (the default, Raghavan), teal, cosmic-light or raghavan */
    @PutMapping("/theme")
    public ResponseEntity<Void> theme(@RequestBody ThemeRequest body, Principal principal) {
        auth.setTheme(currentUser.require(principal), body == null ? null : body.theme());
        return ResponseEntity.noContent().build();
    }
}
