package com.kvs.crm.campaign.controller;

import com.kvs.crm.campaign.service.BroadcastUploadService;
import com.kvs.crm.campaign.service.BroadcastUploadService.Adjustment;
import com.kvs.crm.campaign.service.BroadcastUploadService.UploadInput;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.security.Principal;
import java.util.Map;
import java.util.UUID;

/**
 * Lists uploaded from a file, for broadcasts (docs/plans/26-broadcast-upload.md, phase 2). Admins only: the same rule as
 * creating a broadcast. The rows are other people's phone numbers, so every read is guarded too.
 */
@RestController
@RequestMapping("/api/v1/broadcasts/uploads")
public class BroadcastUploadController {

    private final BroadcastUploadService uploads;
    private final CurrentUser currentUser;

    public BroadcastUploadController(BroadcastUploadService uploads, CurrentUser currentUser) {
        this.uploads = uploads;
        this.currentUser = currentUser;
    }

    /** Body of a changed column or branch */
    public record AdjustRequest(Integer phoneColumn, Integer nameColumn, UUID branchId) {}

    /** Body of the consent confirmation: where the people agreed */
    public record ConsentRequest(String source) {}

    /**
     * Reads a file and stores its rows. {@code replaces} names an earlier upload of the same screen (a different sheet, say),
     * which is removed when this one is stored.
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> upload(@RequestParam("file") MultipartFile file,
                                      @RequestParam("branchId") UUID branchId,
                                      @RequestParam(value = "sheet", required = false) String sheet,
                                      @RequestParam(value = "phoneColumn", required = false) Integer phoneColumn,
                                      @RequestParam(value = "nameColumn", required = false) Integer nameColumn,
                                      @RequestParam(value = "replaces", required = false) UUID replaces,
                                      @RequestParam(value = "marketing", defaultValue = "true") boolean marketing,
                                      Principal principal) throws IOException {
        UploadInput input = new UploadInput(file.getOriginalFilename(), file.getBytes(), branchId, sheet,
                phoneColumn, nameColumn, replaces);
        return uploads.upload(currentUser.require(principal), input, marketing);
    }

    @GetMapping("/{id}")
    public Map<String, Object> view(@PathVariable UUID id,
                                    @RequestParam(value = "marketing", defaultValue = "true") boolean marketing,
                                    Principal principal) {
        return uploads.view(currentUser.require(principal), id, marketing);
    }

    /** Changes the phone or name column, or the branch */
    @PutMapping("/{id}")
    public Map<String, Object> adjust(@PathVariable UUID id, @RequestBody AdjustRequest request,
                                      @RequestParam(value = "marketing", defaultValue = "true") boolean marketing,
                                      Principal principal) {
        return uploads.adjust(currentUser.require(principal), id,
                new Adjustment(request.phoneColumn(), request.nameColumn(), request.branchId()), marketing);
    }

    @PutMapping("/{id}/consent")
    public Map<String, Object> confirmConsent(@PathVariable UUID id, @RequestBody ConsentRequest request,
                                              @RequestParam(value = "marketing", defaultValue = "true") boolean marketing,
                                              Principal principal) {
        return uploads.confirmConsent(currentUser.require(principal), id, request.source(), marketing);
    }

    @DeleteMapping("/{id}/consent")
    public Map<String, Object> withdrawConsent(@PathVariable UUID id,
                                               @RequestParam(value = "marketing", defaultValue = "true") boolean marketing,
                                               Principal principal) {
        return uploads.withdrawConsent(currentUser.require(principal), id, marketing);
    }

    @GetMapping("/{id}/rows")
    public Map<String, Object> rows(@PathVariable UUID id,
                                    @RequestParam(value = "state", required = false) String state,
                                    @RequestParam(value = "marketing", defaultValue = "true") boolean marketing,
                                    @RequestParam(value = "page", defaultValue = "0") int page,
                                    @RequestParam(value = "size", defaultValue = "100") int size,
                                    Principal principal) {
        return uploads.rows(currentUser.require(principal), id, state, marketing, page, size);
    }

    /** The rows in one state as a CSV file, with formulas defused (see the service) */
    @GetMapping(value = "/{id}/rows.csv", produces = "text/csv")
    public ResponseEntity<String> rowsCsv(@PathVariable UUID id,
                                          @RequestParam(value = "state", required = false) String state,
                                          @RequestParam(value = "marketing", defaultValue = "true") boolean marketing,
                                          Principal principal) {
        String body = uploads.csv(currentUser.require(principal), id, state, marketing);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"rows-" + id + ".csv\"")
                .contentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
                .body(body);
    }

    /** Removes an upload no draft has taken ("Use a different file") */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id, Principal principal) {
        uploads.delete(currentUser.require(principal), id);
    }
}
