package com.kvs.crm.sales.controller;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.business.BusinessSettings;
import com.kvs.crm.sales.service.LeadTypeSettings;
import com.kvs.crm.web.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.Map;

/**
 * Which kinds of lead the account has (docs/plans/22-buy-switch.md) and what kind of business it is, with the word for the people
 * it books (docs/plans/40-business-type.md). Everyone signed in reads it; only an admin changes it. A field left out is not changed.
 */
@RestController
@RequestMapping("/api/v1/sales/settings")
public class LeadSettingsController {

    public record Body(Boolean buyEnabled, String businessType, String bookingWord) {
    }

    private final LeadTypeSettings settings;
    private final BusinessSettings business;
    private final CurrentUser currentUser;

    public LeadSettingsController(LeadTypeSettings settings, BusinessSettings business, CurrentUser currentUser) {
        this.settings = settings;
        this.business = business;
        this.currentUser = currentUser;
    }

    @GetMapping
    public Map<String, Object> get(Principal principal) {
        currentUser.require(principal);
        return view();
    }

    @PutMapping
    public Map<String, Object> save(@RequestBody(required = false) Body body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        Body given = body == null ? new Body(null, null, null) : body;
        // With nothing sent, Buy is asked for, so the reply says what is missing (buy_enabled_required)
        if (given.buyEnabled() != null || (given.businessType() == null && given.bookingWord() == null)) {
            settings.setBuyEnabled(caller, given.buyEnabled());
        }
        if (given.businessType() != null || given.bookingWord() != null) {
            business.set(caller, given.businessType(), given.bookingWord());
        }
        return view();
    }

    private Map<String, Object> view() {
        BusinessSettings.Profile profile = business.profile();
        return Map.of("buyEnabled", settings.buyEnabled(), "businessType", profile.type().code(), "bookingWord", profile.word());
    }
}
