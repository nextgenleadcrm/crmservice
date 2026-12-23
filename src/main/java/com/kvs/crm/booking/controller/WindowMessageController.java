package com.kvs.crm.booking.controller;

import com.kvs.crm.booking.service.WindowMessages;
import com.kvs.crm.web.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;

/** The booking messages sent as text inside the 24-hour window, in the tenant's own words. Managers read; admins change. */
@RestController
@RequestMapping("/api/v1/booking/window-messages")
public class WindowMessageController {

    public record SaveBody(String purpose, String language, String body) {
    }

    private final WindowMessages messages;
    private final CurrentUser currentUser;

    public WindowMessageController(WindowMessages messages, CurrentUser currentUser) {
        this.messages = messages;
        this.currentUser = currentUser;
    }

    public record LanguagesBody(List<String> languages) {
    }

    /** The languages in use and the ones that can be chosen */
    @GetMapping("/languages")
    public WindowMessages.Languages languages(Principal principal) {
        return messages.languages(currentUser.require(principal));
    }

    /** Chooses the languages; English always stays on. Admins only. */
    @PutMapping("/languages")
    public WindowMessages.Languages saveLanguages(@RequestBody LanguagesBody body, Principal principal) {
        return messages.saveLanguages(currentUser.require(principal), body.languages());
    }

    /** The messages in one language, en when none is named */
    @GetMapping
    public WindowMessages.Listing list(@RequestParam(required = false) String language, Principal principal) {
        return messages.list(currentUser.require(principal), language);
    }

    /** Saves one message's wording in one language; a blank body goes back to the built-in wording. Admins only. */
    @PutMapping
    public WindowMessages.Message save(@RequestBody SaveBody body, Principal principal) {
        return messages.save(currentUser.require(principal), body.purpose(), body.language(), body.body());
    }
}
