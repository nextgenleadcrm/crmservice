package com.kvs.crm.ai;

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

    public AiController(AiConfigService config, AiUsageService usage, SettingsRateLimiter limiter, CurrentUser currentUser) {
        this.config = config;
        this.usage = usage;
        this.limiter = limiter;
        this.currentUser = currentUser;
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

    @GetMapping("/usage")
    public AiUsageService.Summary usage(@RequestParam(defaultValue = "30") int days, Principal principal) {
        return usage.summary(currentUser.require(principal), days);
    }
}
