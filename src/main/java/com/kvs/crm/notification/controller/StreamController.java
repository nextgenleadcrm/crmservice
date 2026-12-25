package com.kvs.crm.notification.controller;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.SessionGuard;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.notification.service.LiveHub;
import com.kvs.crm.web.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.security.Principal;

/** The live update stream for the signed-in user. Read it with fetch and the bearer header, since EventSource cannot send one. */
@RestController
public class StreamController {

    private final LiveHub hub;
    private final CurrentUser currentUser;

    public StreamController(LiveHub hub, CurrentUser currentUser) {
        this.hub = hub;
        this.currentUser = currentUser;
    }

    @GetMapping(path = "/api/v1/notifications/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(Principal principal, HttpServletRequest request) {
        UserRef caller = currentUser.require(principal);
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        return hub.subscribe(tenant, caller.id(), caller.isManager(), SessionGuard.mobileSession(request) == null);
    }
}
