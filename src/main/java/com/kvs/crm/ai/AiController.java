package com.kvs.crm.ai;

import com.kvs.crm.ai.booking.AgentBooking;
import com.kvs.crm.ai.config.AiConfigService;
import com.kvs.crm.ai.config.AiConfigService.ConfigView;
import com.kvs.crm.ai.config.AiConfigService.SaveRequest;
import com.kvs.crm.ai.config.AiConfigService.TestRequest;
import com.kvs.crm.ai.config.AiConfigService.TestResult;
import com.kvs.crm.ai.usage.AiUsageService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.SettingsRateLimiter;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;

/** The setup of the AI agent and its usage. Admins change the setup and managers read it; only admins see the usage. */
@RestController
@RequestMapping("/api/v1/ai")
public class AiController {

    private final AiConfigService config;
    private final AiUsageService usage;
    private final SettingsRateLimiter limiter;
    private final CurrentUser currentUser;
    private final AgentBooking booking;

    public AiController(AiConfigService config, AiUsageService usage, SettingsRateLimiter limiter, CurrentUser currentUser,
                        AgentBooking booking) {
        this.config = config;
        this.usage = usage;
        this.limiter = limiter;
        this.currentUser = currentUser;
        this.booking = booking;
    }

    /** Whether the agent may book appointments (docs/plans/21-ai-agents.md, booking) */
    public record BookingSetting(boolean enabled) {
    }

    public record BookingBody(Boolean enabled) {
    }

    @GetMapping("/config")
    public ConfigView view(Principal principal) {
        return config.view(currentUser.require(principal));
    }

    @PutMapping("/config")
    public ConfigView save(@RequestBody SaveRequest body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return config.save(caller, body);
    }

    @DeleteMapping("/config")
    public ResponseEntity<Void> delete(Principal principal) {
        config.delete(currentUser.require(principal));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/config/test")
    public TestResult test(@RequestBody TestRequest body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return config.test(caller, body);
    }

    @GetMapping("/booking")
    public BookingSetting booking(Principal principal) {
        return new BookingSetting(booking.view(currentUser.require(principal)));
    }

    @PutMapping("/booking")
    public BookingSetting saveBooking(@RequestBody(required = false) BookingBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return new BookingSetting(booking.set(caller, body == null ? null : body.enabled()));
    }

    @GetMapping("/usage")
    public AiUsageService.Summary usage(@RequestParam(defaultValue = "30") int days, Principal principal) {
        return usage.summary(currentUser.require(principal), days);
    }
}
