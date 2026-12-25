package com.kvs.crm.auth.mobile;

import jakarta.servlet.http.HttpServletRequest;

import java.util.List;

/** The mobile app's calls that need no access token. Exact paths: anything else under /auth/mobile needs one. */
public final class MobilePaths {

    public static final List<String> PUBLIC = List.of("/api/v1/auth/mobile/login", "/api/v1/auth/mobile/refresh",
            "/api/v1/auth/mobile/logout", "/api/v1/auth/mobile/config");

    private MobilePaths() {
    }

    public static boolean isPublic(HttpServletRequest request) {
        return PUBLIC.stream().anyMatch(path -> request.getRequestURI().equals(request.getContextPath() + path));
    }
}
