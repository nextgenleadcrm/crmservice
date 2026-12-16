package com.kvs.crm.booking.controller;

import com.kvs.crm.booking.service.WindowMessages;
import com.kvs.crm.web.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;

/** The booking messages sent as text inside the 24-hour window, in the tenant's own words. Managers read; admins change. */
@RestController
@RequestMapping("/api/v1/booking/window-messages")
public class WindowMessageController {

    public record SaveBody(String purpose, String body) {
    }

    private final WindowMessages messages;
    private final CurrentUser currentUser;

    public WindowMessageController(WindowMessages messages, CurrentUser currentUser) {
        this.messages = messages;
        this.currentUser = currentUser;
    }

    @GetMapping
    public WindowMessages.Listing list(Principal principal) {
        return messages.list(currentUser.require(principal));
    }

    /** Saves one message's wording; a blank body goes back to the built-in wording. Admins only. */
    @PutMapping
    public WindowMessages.Message save(@RequestBody SaveBody body, Principal principal) {
        return messages.save(currentUser.require(principal), body.purpose(), body.body());
    }
}
