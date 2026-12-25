package com.kvs.crm.channel.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.web.PublicUrls;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.EmbeddedSignupService;
import com.kvs.crm.channel.service.MetaCallException;
import com.kvs.crm.channel.service.BillingSummaryService;
import com.kvs.crm.channel.service.BillingSwitchService;
import com.kvs.crm.channel.service.MetaError;
import com.kvs.crm.channel.service.SettingsRateLimiter;
import com.kvs.crm.channel.service.WhatsAppAppSettingsService;
import com.kvs.crm.channel.service.WhatsAppAppSettingsService.AppView;
import com.kvs.crm.channel.service.WhatsAppAppSettingsService.SaveRequest;
import com.kvs.crm.channel.service.WhatsAppNumberService;
import com.kvs.crm.channel.service.WhatsAppNumberService.NumberRequest;
import com.kvs.crm.channel.service.WhatsAppNumberService.NumberView;
import com.kvs.crm.web.CurrentUser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The admin Settings page's WhatsApp endpoints. ADMIN only; the check is in the services. */
@RestController
@RequestMapping("/api/v1/channel/settings/whatsapp")
public class WhatsAppSettingsController {

    /** The body of an app-level save. toString hides the secrets, so a logged request never shows them. */
    public record AppSaveBody(String appId, String appSecret, String verifyToken) {
        @Override
        public String toString() {
            return "AppSaveBody[appId=" + appId + ", appSecret=***, verifyToken=***]";
        }
    }

    /** The body of a number save. toString hides the token and the PIN. */
    public record NumberSaveBody(String phoneNumberId, String wabaId, String accessToken,
                                 // WRITE_ONLY: read from the request, never written out, so the request log (which serializes the
                                 // arguments) cannot show it. The shared log masker does not know the name "pin".
                                 @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String pin, String label) {
        @Override
        public String toString() {
            return "NumberSaveBody[phoneNumberId=" + phoneNumberId + ", wabaId=" + wabaId + ", accessToken=***, pin=***, label=" + label + "]";
        }
    }

    /**
     * Everything the Settings page shows, in one call. webhookUrl is null until CRM_PUBLIC_URL is set. signInAddress is the
     * tenant's own address (plan 25, PublicUrls.appOrigin): where its people sign in.
     */
    public record Overview(AppView app, NumberView number, String webhookUrl, Instant lastEventAt, String publicOrigin,
                           String signInAddress, EmbeddedSignupService.Status embeddedSignup) {
    }

    private final WhatsAppAppSettingsService app;
    private final WhatsAppNumberService numbers;
    private final SettingsRateLimiter limiter;
    private final CurrentUser currentUser;
    private final BillingSwitchService billing;
    private final BillingSummaryService billingSummaries;
    private final PublicUrls urls;
    private final EmbeddedSignupService embeddedSignup;

    private final String contextPath;

    public WhatsAppSettingsController(WhatsAppAppSettingsService app, WhatsAppNumberService numbers,
                                      SettingsRateLimiter limiter, CurrentUser currentUser, BillingSwitchService billing,
                                      BillingSummaryService billingSummaries, PublicUrls urls,
                                      EmbeddedSignupService embeddedSignup,

                                      @Value("${server.servlet.context-path:}") String contextPath) {
        this.app = app;
        this.numbers = numbers;
        this.limiter = limiter;
        this.currentUser = currentUser;
        this.billing = billing;
        this.billingSummaries = billingSummaries;
        this.urls = urls;
        this.embeddedSignup = embeddedSignup;

        this.contextPath = contextPath == null ? "" : contextPath;
    }

    @GetMapping
    public Overview overview(Principal principal) {
        UserRef caller = currentUser.require(principal);
        AppView appView = app.view(caller);
        NumberView number = numbers.view(caller);
        String signIn = TenantContext.current().map(urls::appOrigin).orElse(null);
        return new Overview(appView, number, webhookUrl(), numbers.lastEventAt(), app.publicOrigin(), signIn,
                embeddedSignup.status(caller));
    }

    @GetMapping("/app")
    public AppView appSettings(Principal principal) {
        return app.view(currentUser.require(principal));
    }

    @PutMapping("/app")
    public AppView saveApp(@RequestBody AppSaveBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return app.save(caller, new SaveRequest(body.appId(), body.appSecret(), body.verifyToken()));
    }

    @PutMapping("/number")
    public NumberView saveNumber(@RequestBody NumberSaveBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return numbers.save(caller, new NumberRequest(body.phoneNumberId(), body.wabaId(), body.accessToken(), body.pin(),
                body.label()));
    }

    @PostMapping("/test")
    public NumberView testNumber(Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return numbers.test(caller);
    }

    /** Every WhatsApp number of the tenant. */
    @GetMapping("/numbers")
    public List<NumberView> listNumbers(Principal principal) {
        return numbers.list(currentUser.require(principal));
    }

    /** Adds a number to the tenant. */
    @PostMapping("/numbers")
    public NumberView addNumber(@RequestBody NumberSaveBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return numbers.save(caller, new NumberRequest(body.phoneNumberId(), body.wabaId(), body.accessToken(), body.pin(),
                body.label()));
    }

    /** Updates a saved number. The path names it; the body carries the new token, WABA, PIN or label. */
    @PutMapping("/numbers/{phoneNumberId}")
    public NumberView updateNumber(@PathVariable String phoneNumberId, @RequestBody NumberSaveBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return numbers.save(caller, new NumberRequest(phoneNumberId, body.wabaId(), body.accessToken(), body.pin(),
                body.label()));
    }

    public record AnswersFirstBody(String answersFirst) {
    }

    /** Who answers first on a number: LEAD_DESK or PHONE_APP (a coexistence number only). Admin only. */
    @PutMapping("/numbers/{phoneNumberId}/answers-first")
    public java.util.Map<String, String> answersFirst(@PathVariable String phoneNumberId, @RequestBody AnswersFirstBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return numbers.setAnswersFirst(caller, phoneNumberId, body.answersFirst());
    }

    @PostMapping("/numbers/{phoneNumberId}/test")
    public NumberView testOneNumber(@PathVariable String phoneNumberId, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return numbers.test(caller, phoneNumberId);
    }

    @PutMapping("/numbers/{phoneNumberId}/default")
    public NumberView makeDefault(@PathVariable String phoneNumberId, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return numbers.makeDefault(caller, phoneNumberId);
    }

    @DeleteMapping("/numbers/{phoneNumberId}")
    public ResponseEntity<Void> removeNumber(@PathVariable String phoneNumberId, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        numbers.remove(caller, phoneNumberId);
        return ResponseEntity.noContent().build();
    }

    // The public address of the service (the callback and the Exotel URLs) has no endpoint here: it is one for the whole platform,
    // so no tenant admin may change it. Settings only shows it (Overview.webhookUrl); the operator sets it (plan 18, B2).

    /** The Billing tab's two switches. */
    @GetMapping("/billing")
    public BillingSwitchService.Switches billing(Principal principal) {
        return billing.view(currentUser.require(principal));
    }

    /** What Meta bills for the account over the last N days (Meta's approximate figures). refresh=true skips the 15-minute cache. */
    @GetMapping("/billing/summary")
    public BillingSummaryService.Summary billingSummary(@RequestParam(defaultValue = "7") int days,
                                                       @RequestParam(defaultValue = "false") boolean refresh, Principal principal) {
        return billingSummaries.summary(currentUser.require(principal), days, refresh);
    }

    @PutMapping("/billing")
    public BillingSwitchService.Switches saveBilling(@RequestBody BillingSwitchService.SwitchRequest body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return billing.save(caller, body);
    }

    @DeleteMapping("/number")
    public ResponseEntity<Void> resetNumber(Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        numbers.reset(caller);
        return ResponseEntity.noContent().build();
    }

    /** Meta refused a call. The page shows the step, Meta's code and trace ID, and Meta's message. Nothing was saved. */
    @ExceptionHandler(MetaCallException.class)
    public ResponseEntity<Map<String, Object>> metaRefused(MetaCallException e) {
        MetaError error = e.error();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "meta_rejected");
        body.put("step", error.step());
        body.put("code", error.code());
        body.put("subcode", error.subcode());
        body.put("fbtraceId", error.fbtraceId());
        body.put("message", error.detail() == null ? error.message() : error.message().replaceAll("\\.$", "") + ". " + error.detail());
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(body);
    }

    private String webhookUrl() {
        String origin = app.publicOrigin();
        if (origin == null) {
            return null;
        }
        return origin + contextPath + "/api/v1/public/webhooks/whatsapp";
    }
}
