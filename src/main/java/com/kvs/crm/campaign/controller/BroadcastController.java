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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Broadcasts for managers and admins (docs/plans/17-broadcasts.md). Reps get 403. Phase 1: drafts and preview. */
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

    /** Who it reaches and who is left out, with the message for 3 sample contacts */
    @PostMapping("/preview")
    public Map<String, Object> preview(@RequestBody BroadcastRequest request, Principal principal) {
        return broadcasts.preview(currentUser.require(principal), request);
    }
}
