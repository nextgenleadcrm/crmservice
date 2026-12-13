package com.kvs.crm.automation.controller;

import com.kvs.crm.automation.service.FlowMedia;
import com.kvs.crm.automation.service.FlowService;
import com.kvs.crm.automation.service.FlowService.CreateBody;
import com.kvs.crm.automation.service.FlowService.FlowBody;
import com.kvs.crm.web.CurrentUser;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.Map;
import java.util.UUID;

/**
 * The flows (plan 16): the list, drafts, saving with the validator, activation, copies, deletion and the runs.
 * Admins write and managers read; the rules are checked in FlowService.
 */
@RestController
@RequestMapping("/api/v1/automation/flows")
public class FlowController {

    private final FlowService service;
    private final CurrentUser currentUser;
    private final FlowMedia media;

    public FlowController(FlowService service, CurrentUser currentUser, FlowMedia media) {
        this.service = service;
        this.currentUser = currentUser;
        this.media = media;
    }

    /**
     * A file for a flow step, as multipart "file" (plan 24): kind "image" (a JPG or PNG of up to 5 MB, for Send a picture or
     * above Ask with buttons) or "document" (a PDF of up to 10 MB, for Send a document). Admins.
     */
    @PostMapping(value = "/media", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
    public FlowMedia.Info uploadMedia(@RequestParam("file") org.springframework.web.multipart.MultipartFile file,
                                      @RequestParam(value = "kind", defaultValue = "image") String kind,
                                      Principal principal) throws java.io.IOException {
        FlowMedia.Kind k = "document".equals(kind) ? FlowMedia.Kind.DOCUMENT : FlowMedia.Kind.IMAGE;
        return media.upload(currentUser.require(principal), k, file.getOriginalFilename(), file.getBytes());
    }

    /** The file itself, for the editor's preview (read with the bearer token). Every role reads flows. */
    @GetMapping("/media/{mediaId}")
    public org.springframework.http.ResponseEntity<byte[]> mediaFile(@PathVariable UUID mediaId, Principal principal) {
        currentUser.require(principal);
        FlowMedia.Item item = media.get(mediaId).orElseThrow(com.kvs.crm.web.ApiException::notFound);
        return org.springframework.http.ResponseEntity.ok()
                .contentType(org.springframework.http.MediaType.parseMediaType(item.contentType()))
                .header("Cache-Control", "private, max-age=3600")
                .header("Content-Disposition", "inline; filename=\"" + item.fileName() + "\"")
                .body(media.bytes(mediaId).orElseThrow(com.kvs.crm.web.ApiException::notFound));
    }

    @GetMapping
    public Object list(Principal principal) {
        return service.list(currentUser.require(principal));
    }

    @PostMapping
    public Object create(@RequestBody(required = false) CreateBody body, Principal principal) {
        return service.create(currentUser.require(principal), body);
    }

    /** Products, doctors, branches and approved templates for the builder's pickers */
    @GetMapping("/sources")
    public Map<String, Object> sources(Principal principal) {
        return service.sources(currentUser.require(principal));
    }

    @GetMapping("/runs/{runId}")
    public Object run(@PathVariable UUID runId, Principal principal) {
        return service.run(currentUser.require(principal), runId);
    }

    @GetMapping("/{id}")
    public Object get(@PathVariable UUID id, Principal principal) {
        return service.get(currentUser.require(principal), id);
    }

    /** Saves a draft with its steps; the response carries the validator's issues */
    @PutMapping("/{id}")
    public Object save(@PathVariable UUID id, @RequestBody FlowBody body, Principal principal) {
        return service.save(currentUser.require(principal), id, body);
    }

    @PostMapping("/{id}/activate")
    public Object activate(@PathVariable UUID id, Principal principal) {
        return service.activate(currentUser.require(principal), id);
    }

    @PostMapping("/{id}/deactivate")
    public Object deactivate(@PathVariable UUID id, Principal principal) {
        return service.deactivate(currentUser.require(principal), id);
    }

    @PostMapping("/{id}/duplicate")
    public Object duplicate(@PathVariable UUID id, Principal principal) {
        return service.duplicate(currentUser.require(principal), id);
    }

    /** Deletes a flow with no runs; one with runs is archived */
    @DeleteMapping("/{id}")
    public Object delete(@PathVariable UUID id, Principal principal) {
        return service.delete(currentUser.require(principal), id);
    }

    @GetMapping("/{id}/runs")
    public Object runs(@PathVariable UUID id, @RequestParam(required = false) String status,
                       @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
                       Principal principal) {
        return service.runs(currentUser.require(principal), id, status, page, size);
    }
}
