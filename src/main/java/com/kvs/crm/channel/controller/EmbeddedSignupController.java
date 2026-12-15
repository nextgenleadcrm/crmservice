package com.kvs.crm.channel.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.EmbeddedSignupRefused;
import com.kvs.crm.channel.service.EmbeddedSignupService;
import com.kvs.crm.channel.service.EmbeddedSignupService.Session;
import com.kvs.crm.channel.service.EmbeddedSignupService.Status;
import com.kvs.crm.channel.service.MetaError;
import com.kvs.crm.channel.service.PhoneSyncService;
import com.kvs.crm.channel.service.WhatsAppNumberService.NumberView;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Connect with Meta: the platform's Embedded Signup (docs/plans/23-whatsapp-embedded-signup.md, §4). ADMIN only, checked in the
 * service. Every body whose value is a secret is WRITE_ONLY, and its toString hides it, so a logged request never shows one.
 */
@RestController
@RequestMapping("/api/v1/channel/settings/whatsapp/embedded-signup")
public class EmbeddedSignupController {

    /** The pop-up's result as the browser posts it. {@code state}, {@code code} and {@code pin} are never written out. */
    public record CompleteBody(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String state,
                               @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String code,
                               String wabaId, String phoneNumberId, String businessId,
                               @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String pin) {
        @Override
        public String toString() {
            return "CompleteBody[state=***, code=***, wabaId=" + wabaId + ", phoneNumberId=" + phoneNumberId
                    + ", businessId=" + businessId + ", pin=***]";
        }
    }

    /** A PIN for registration. Never stored, never written out. */
    public record PinBody(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String pin) {
        @Override
        public String toString() {
            return "PinBody[pin=***]";
        }
    }

    /** What the pop-up reports when it stops: CANCEL or ERROR, with the step and Meta's session ID. */
    public record EventBody(String type, String currentStep, String errorCode, String errorMessage, String metaSessionId) {
    }

    private final EmbeddedSignupService service;
    private final PhoneSyncService phoneSync;
    private final CurrentUser currentUser;

    public EmbeddedSignupController(EmbeddedSignupService service, PhoneSyncService phoneSync, CurrentUser currentUser) {
        this.service = service;
        this.phoneSync = phoneSync;
        this.currentUser = currentUser;
    }

    @GetMapping
    public Status status(Principal principal) {
        return service.status(currentUser.require(principal));
    }

    /** A sign-up mode: STANDARD (the default) or COEXISTENCE (the number stays on the WhatsApp Business app, plan 29). */
    public record StartBody(String mode) {
    }

    @PostMapping("/sessions")
    public Session start(@RequestBody(required = false) StartBody body, Principal principal) {
        return service.start(currentUser.require(principal), body == null ? null : body.mode());
    }

    /** Which of the one-time syncs to ask Meta for (plan 29, §2). */
    public record SyncBody(boolean contacts, boolean history) {
    }

    @GetMapping("/numbers/{phoneNumberId}/phone-sync")
    public PhoneSyncService.SyncView syncState(@PathVariable String phoneNumberId, Principal principal) {
        return phoneSync.view(currentUser.require(principal), phoneNumberId);
    }

    @PostMapping("/numbers/{phoneNumberId}/phone-sync")
    public PhoneSyncService.SyncView sync(@PathVariable String phoneNumberId, @RequestBody SyncBody body, Principal principal) {
        return phoneSync.request(currentUser.require(principal), phoneNumberId,
                new PhoneSyncService.Kinds(body.contacts(), body.history()));
    }

    @PostMapping("/sessions/{id}/event")
    public ResponseEntity<Void> event(@PathVariable UUID id, @RequestBody EventBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        service.event(caller, id, body.type(), body.currentStep(), body.errorCode(), body.errorMessage(), body.metaSessionId());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/complete")
    public NumberView complete(@RequestBody CompleteBody body, Principal principal) {
        return service.complete(currentUser.require(principal), body.state(), body.code(), body.wabaId(), body.phoneNumberId(),
                body.businessId(), body.pin());
    }

    @PostMapping("/numbers/{phoneNumberId}/register")
    public NumberView register(@PathVariable String phoneNumberId, @RequestBody PinBody body, Principal principal) {
        return service.register(currentUser.require(principal), phoneNumberId, body.pin());
    }

    @PostMapping("/numbers/{phoneNumberId}/subscribe")
    public NumberView subscribe(@PathVariable String phoneNumberId, Principal principal) {
        return service.subscribe(currentUser.require(principal), phoneNumberId);
    }

    /** A refusal. Meta's own answer, when there is one, goes under {@code meta} so the page can quote the trace ID. */
    @ExceptionHandler(EmbeddedSignupRefused.class)
    public ResponseEntity<Map<String, Object>> refused(EmbeddedSignupRefused e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.code());
        body.put("message", e.getMessage());
        MetaError meta = e.meta();
        if (meta != null) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("step", meta.step());
            detail.put("code", meta.code());
            detail.put("subcode", meta.subcode());
            detail.put("fbtraceId", meta.fbtraceId());
            detail.put("message", meta.message());
            body.put("meta", detail);
        }
        HttpStatus status = e.status();
        return ResponseEntity.status(status).body(body);
    }
}
