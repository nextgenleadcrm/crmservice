package com.kvs.crm.sales.controller;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.sales.service.CallbackTasks;
import com.kvs.crm.sales.service.LeadQueryService;
import com.kvs.crm.sales.service.LeadStageService;
import com.kvs.crm.web.ApiException;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/leads")
public class LeadController {

    /** A partial update: fields left out are not changed. clearFollowUp true takes the follow-up date away: the follow-up is done. */
    public record LeadPatch(String stage, String status, String lostReason, BigDecimal value, String product,
                            Instant nextFollowUpAt, String notes, Integer version, Boolean clearFollowUp) {
    }

    private final LeadQueryService queries;
    private final LeadStageService stages;
    private final com.kvs.crm.sales.service.LeadMoveService moves;
    private final CurrentUser currentUser;
    private final Clock clock;
    private final CallbackTasks callbacks;

    public LeadController(LeadQueryService queries, LeadStageService stages, com.kvs.crm.sales.service.LeadMoveService moves,
                          CurrentUser currentUser, Clock clock, CallbackTasks callbacks) {
        this.callbacks = callbacks;
        this.moves = moves;
        this.queries = queries;
        this.stages = stages;
        this.currentUser = currentUser;
        this.clock = clock;
    }

    @GetMapping
    public ResponseEntity<Object> list(@RequestParam(required = false) String scope,
                                       @RequestParam(required = false) String stage,
                                       @RequestParam(required = false) String q,
                                       @RequestParam(required = false) String branchId,
                                       @RequestParam(required = false) String sort,
                                       @RequestParam(required = false) String dir,
                                       @RequestParam(required = false) String entryNumber,
                                       @RequestParam(defaultValue = "0") int page,
                                       @RequestParam(defaultValue = "50") int size,
                                       Principal principal) {
        UserRef caller = currentUser.require(principal);
        return ResponseEntity.ok(queries.list(caller,
                new LeadQueryService.ListQuery(scope, stage, q, branchId, entryNumber, sort, dir, page, size), clock.instant()));
    }

    /** How many leads of the list came in on each business number: the Queue's number chips (plan 10, phase 4) */
    @GetMapping("/entry-numbers")
    public ResponseEntity<Object> entryNumbers(@RequestParam(required = false) String scope,
                                               @RequestParam(required = false) String branchId,
                                               Principal principal) {
        return ResponseEntity.ok(queries.entryNumbers(currentUser.require(principal), scope, branchId));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Object> detail(@PathVariable UUID id, Principal principal) {
        UserRef caller = currentUser.require(principal);
        return ResponseEntity.ok(queries.detail(caller, id, clock.instant()));
    }

    /** The phone-app history band of a lead's contact (plan 29, §6): read-only, 50 at a time, older with ?before= */
    @GetMapping("/{id}/phone-history")
    public ResponseEntity<Object> phoneHistory(@PathVariable UUID id,
                                               @RequestParam(required = false) java.time.Instant before,
                                               @RequestParam(defaultValue = "50") int limit,
                                               Principal principal) {
        UserRef caller = currentUser.require(principal);
        return ResponseEntity.ok(queries.phoneHistory(caller, id, before, limit));
    }

    @PatchMapping("/{id}")
    public ResponseEntity<Object> patch(@PathVariable UUID id, @RequestBody LeadPatch body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        stages.patch(caller, id, new LeadStageService.Patch(body.stage(), body.status(), body.lostReason(), body.value(),
                body.product(), body.nextFollowUpAt(), body.notes(), body.version(), Boolean.TRUE.equals(body.clearFollowUp())), clock.instant());
        return ResponseEntity.ok(queries.detail(caller, id, clock.instant()));
    }

    /** The Done button of a call-back under Tasks. Answers {doneAt}, for Undo. */
    @PostMapping("/{id}/callback/done")
    public ResponseEntity<Object> callbackDone(@PathVariable UUID id, Principal principal) {
        UserRef caller = currentUser.require(principal);
        return ResponseEntity.ok(Map.of("doneAt", callbacks.done(caller, id, clock.instant())));
    }

    /** {doneAt} as callback/done answered it */
    public record CallbackUndo(Instant doneAt) {
    }

    @PostMapping("/{id}/callback/undo")
    public ResponseEntity<Object> callbackUndo(@PathVariable UUID id, @RequestBody CallbackUndo body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        if (body == null || body.doneAt() == null) {
            throw ApiException.badRequest("done_at_required", "Send the doneAt that Done answered");
        }
        callbacks.undo(caller, id, body.doneAt());
        return ResponseEntity.ok(queries.detail(caller, id, clock.instant()));
    }

    /** The details of a product lead. All three fields are written: an empty one clears it. version is optional, as in LeadPatch. */
    public record OrderBody(Integer quantity, String size, String deliveryAddress, Integer version) {
    }

    @PutMapping("/{id}/order")
    public ResponseEntity<Object> order(@PathVariable UUID id, @RequestBody OrderBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        stages.setOrder(caller, id, body.quantity(), body.size(), body.deliveryAddress(), body.version(), clock.instant());
        return ResponseEntity.ok(queries.detail(caller, id, clock.instant()));
    }

    /** Copies the lead's delivery address to its customer's contact. Returns the lead as it now is. */
    @PostMapping("/{id}/save-address-to-contact")
    public ResponseEntity<Object> saveAddressToContact(@PathVariable UUID id, Principal principal) {
        UserRef caller = currentUser.require(principal);
        stages.saveAddressToContact(caller, id, clock.instant());
        return ResponseEntity.ok(queries.detail(caller, id, clock.instant()));
    }

    /** Moves the lead to another branch: {branchId}. Its owner stays (docs/plans/35-number-routing.md). */
    public record BranchBody(UUID branchId) {
    }

    @PutMapping("/{id}/branch")
    public ResponseEntity<Object> moveBranch(@PathVariable UUID id, @RequestBody BranchBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        moves.moveToBranch(caller, id, body == null ? null : body.branchId(), clock.instant());
        return ResponseEntity.ok(queries.detail(caller, id, clock.instant()));
    }
}
