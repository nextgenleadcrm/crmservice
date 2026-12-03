package com.kvs.crm.contact.controller;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.contact.service.OptOutService;
import com.kvs.crm.web.ApiException;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.time.Clock;
import java.util.UUID;

/**
 * A manager sets or clears a contact's broadcast opt-out by hand, for a customer who asks on a call
 * (docs/plans/17-broadcasts.md). A manager reaches only contacts with a conversation at their branches.
 */
@RestController
@RequestMapping("/api/v1/contacts")
public class OptOutController {

    public record OptOutRequest(boolean optedOut) {
    }

    private final OptOutService optOut;
    private final CurrentUser currentUser;
    private final LeadAccess access;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public OptOutController(OptOutService optOut, CurrentUser currentUser, LeadAccess access, JdbcTemplate jdbc, Clock clock) {
        this.optOut = optOut;
        this.currentUser = currentUser;
        this.access = access;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @PutMapping("/{id}/opt-out")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void set(@PathVariable UUID id, @RequestBody OptOutRequest request, Principal principal) {
        UserRef caller = currentUser.require(principal);
        access.requireManager(caller);
        String scope = caller.isAdmin() ? ""
                : " AND EXISTS (SELECT 1 FROM conversations cv WHERE cv.contact_id = c.id AND cv.branch_id IN "
                + "(SELECT ub.branch_id FROM user_branch ub WHERE ub.user_id = CAST(? AS uuid)))";
        Object[] args = caller.isAdmin() ? new Object[]{id} : new Object[]{id, caller.id().toString()};
        Boolean visible = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM contacts c WHERE c.id = ?" + scope + ")", Boolean.class, args);
        if (!Boolean.TRUE.equals(visible)) {
            throw ApiException.notFound();
        }
        optOut.set(id, request.optedOut(), clock.instant());
    }
}
