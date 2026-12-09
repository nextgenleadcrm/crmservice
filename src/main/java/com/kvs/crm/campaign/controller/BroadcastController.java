package com.kvs.crm.campaign.controller;

import com.kvs.crm.campaign.service.BroadcastService;
import com.kvs.crm.campaign.service.BroadcastService.BroadcastRequest;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Broadcasts for managers and admins (docs/plans/17-broadcasts.md). Reps get 403. Drafts, preview and sending. */
@RestController
@RequestMapping("/api/v1/broadcasts")
public class BroadcastController {

    private final BroadcastService broadcasts;
    private final CurrentUser currentUser;

    public BroadcastController(BroadcastService broadcasts, CurrentUser currentUser) {
        this.broadcasts = broadcasts;
        this.currentUser = currentUser;
    }

    @GetMapping
    public List<Map<String, Object>> list(Principal principal) {
        return broadcasts.list(currentUser.require(principal));
    }

    /** Numbers, templates by WhatsApp account, and the audience filters, for the New broadcast wizard */
    @GetMapping("/options")
    public Map<String, Object> options(Principal principal) {
        return broadcasts.options(currentUser.require(principal));
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable UUID id, Principal principal) {
        return broadcasts.get(currentUser.require(principal), id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody BroadcastRequest request, Principal principal) {
        return broadcasts.create(currentUser.require(principal), request);
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable UUID id, @RequestBody BroadcastRequest request, Principal principal) {
        return broadcasts.update(currentUser.require(principal), id, request);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id, Principal principal) {
        broadcasts.delete(currentUser.require(principal), id);
    }

    /** Send now, or at the next business-hours opening (status scheduled) */
    @PostMapping("/{id}/send")
    public Map<String, Object> send(@PathVariable UUID id, Principal principal) {
        return broadcasts.send(currentUser.require(principal), id);
    }

    /** Body {"at": "2026-12-14T04:30:00Z"}: sends then, or at the next business-hours opening after it */
    public record ScheduleRequest(java.time.Instant at) {
    }

    @PostMapping("/{id}/schedule")
    public Map<String, Object> schedule(@PathVariable UUID id, @RequestBody ScheduleRequest request, Principal principal) {
        return broadcasts.schedule(currentUser.require(principal), id, request == null ? null : request.at());
    }

    /** Scheduled, sending or paused → cancelled; rows not yet sent are never sent */
    @PostMapping("/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable UUID id, Principal principal) {
        return broadcasts.cancel(currentUser.require(principal), id);
    }

    /** Sends again the failed rows whose error can succeed later, and the rows a paused broadcast had not reached */
    @PostMapping("/{id}/retry-failed")
    public Map<String, Object> retryFailed(@PathVariable UUID id, Principal principal) {
        return broadcasts.retryFailed(currentUser.require(principal), id);
    }

    /** Recipients, paged, optionally of one status; phones masked */
    @GetMapping("/{id}/recipients")
    public Map<String, Object> recipients(@PathVariable UUID id, @RequestParam(required = false) String status,
                                          @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
                                          Principal principal) {
        return broadcasts.recipients(currentUser.require(principal), id, status, page, size);
    }

    /** Who it reaches and who is left out, with the message for 3 sample contacts */
    @PostMapping("/preview")
    public Map<String, Object> preview(@RequestBody BroadcastRequest request, Principal principal) {
        return broadcasts.preview(currentUser.require(principal), request);
    }
}
