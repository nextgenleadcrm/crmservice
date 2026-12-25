package com.kvs.crm.auth.mobile;

import com.kvs.crm.auth.service.SessionGuard;
import com.kvs.crm.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** The mobile app's sign-in, refresh, sign-out and push token. The first four are public (MobilePaths). */
@RestController
@RequestMapping("/api/v1/auth/mobile")
public class MobileAuthController {

    private static final Logger log = LoggerFactory.getLogger(MobileAuthController.class);
    private static final Pattern PUSH_TOKEN = Pattern.compile("Expo(nent)?PushToken\\[[A-Za-z0-9_-]{1,200}]");

    // Not records: a record's text form would hold the password or the token
    public static class LoginRequest {
        public String identifier;
        public String password;
        public String platform;
        public String deviceName;
        public String appVersion;
    }

    public static class RefreshRequest {
        public String refreshToken;
        public String appVersion;
    }

    public static class PushTokenRequest {
        public String token;
    }

    private final MobileAuthService mobile;
    private final MobileSessions sessions;
    private final MobileAppProperties app;

    public MobileAuthController(MobileAuthService mobile, MobileSessions sessions, MobileAppProperties app) {
        this.mobile = mobile;
        this.sessions = sessions;
        this.app = app;
    }

    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody LoginRequest body, HttpServletRequest request) {
        return mobile.login(body.identifier, body.password, body.platform, body.deviceName, body.appVersion, request.getServerName());
    }

    @PostMapping("/refresh")
    public Map<String, Object> refresh(@RequestBody RefreshRequest body, HttpServletRequest request) {
        return mobile.refresh(body.refreshToken, body.appVersion, request.getServerName());
    }

    /** Never fails: the app forgets its tokens whatever the answer is */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@RequestBody(required = false) RefreshRequest body) {
        try {
            mobile.logout(body == null ? null : body.refreshToken);
        } catch (RuntimeException e) {
            log.warn("A mobile sign-out could not be saved: {}", e.getClass().getSimpleName());
        }
        return ResponseEntity.noContent().build();
    }

    /** Never refuses a platform it doesn't know: an old app must always learn that it is too old */
    @GetMapping("/config")
    public Map<String, Object> config(@RequestParam(required = false) String platform) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("minVersion", app.minVersion());
        out.put("storeUrl", app.storeUrl(platform));
        return out;
    }

    @PutMapping("/push-token")
    public ResponseEntity<Void> pushToken(@RequestBody PushTokenRequest body, HttpServletRequest request) {
        UUID session = SessionGuard.mobileSession(request);
        if (session == null) {
            throw ApiException.badRequest("not_a_mobile_session", "Only the mobile app can save a push token");
        }
        if (body.token != null && !PUSH_TOKEN.matcher(body.token).matches()) {
            throw ApiException.badRequest("bad_push_token", "This is not an Expo push token");
        }
        sessions.setPushToken(session, body.token);
        return ResponseEntity.noContent().build();
    }
}
