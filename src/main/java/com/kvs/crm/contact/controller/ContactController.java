package com.kvs.crm.contact.controller;

import com.kvs.crm.channel.service.PhoneHistory;
import com.kvs.crm.contact.service.ContactQueryService;
import com.kvs.crm.web.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Contacts for managers and admins. Reps get 403. */
@RestController
@RequestMapping("/api/v1/contacts")
public class ContactController {

    private final ContactQueryService contacts;
    private final CurrentUser currentUser;

    public ContactController(ContactQueryService contacts, CurrentUser currentUser) {
        this.contacts = contacts;
        this.currentUser = currentUser;
    }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false) String q,
                                          @RequestParam(required = false) String branchId,
                                          @RequestParam(required = false) String consent,
                                          Principal principal) {
        return contacts.list(currentUser.require(principal), q, branchId, consent);
    }

    /** The registered business numbers, for the Contacts number filter */
    @GetMapping("/numbers")
    public List<ContactQueryService.BusinessNumber> numbers(Principal principal) {
        return contacts.numbers(currentUser.require(principal));
    }

    /** One page of the Contacts page: 25 contacts of the tab, with the count of every tab. Read only. */
    @GetMapping("/page")
    public ContactQueryService.ContactPage page(@RequestParam(required = false) String q,
                                                @RequestParam(required = false) String branchId,
                                                @RequestParam(required = false) String entryNumber,
                                                @RequestParam(required = false) String tab,
                                                @RequestParam(required = false) String sort,
                                                @RequestParam(required = false) String dir,
                                                @RequestParam(defaultValue = "1") int page,
                                                Principal principal) {
        return contacts.page(currentUser.require(principal), q, branchId, entryNumber, tab, sort, dir, page);
    }

    /** Every contact of the tab, search and sort, not paged: the Contacts page's CSV download */
    @GetMapping("/export")
    public List<Map<String, Object>> export(@RequestParam(required = false) String q,
                                            @RequestParam(required = false) String branchId,
                                            @RequestParam(required = false) String entryNumber,
                                            @RequestParam(required = false) String tab,
                                            @RequestParam(required = false) String sort,
                                            @RequestParam(required = false) String dir,
                                            Principal principal) {
        return contacts.export(currentUser.require(principal), q, branchId, entryNumber, tab, sort, dir);
    }

    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable UUID id, Principal principal) {
        return contacts.detail(currentUser.require(principal), id);
    }

    /** The phone-app history of a contact, read only, 50 at a time, older with ?before= (plan 29, §6) */
    @GetMapping("/{id}/phone-history")
    public PhoneHistory.Page phoneHistory(@PathVariable UUID id,
                                          @RequestParam(required = false) java.time.Instant before,
                                          @RequestParam(defaultValue = "50") int limit,
                                          Principal principal) {
        return contacts.phoneHistory(currentUser.require(principal), id, before, limit);
    }
}
