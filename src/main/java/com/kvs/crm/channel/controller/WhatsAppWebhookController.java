package com.kvs.crm.channel.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.channel.entity.ChannelNumber;
import com.kvs.crm.channel.entity.ChannelNumberId;
import com.kvs.crm.channel.job.WhatsAppInboundJob;
import com.kvs.crm.channel.repo.ChannelNumberRepository;
import com.kvs.crm.channel.service.SignatureVerifier;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.channel.service.WebhookIntake;
import com.kvs.crm.inbox.service.WhatsAppCallService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Meta's WhatsApp callback. The GET answers the subscription handshake. The POST checks the signature over the raw body
 * against each tenant's own app secret, stores the event and queues its job for the tenant that owns the phone_number_id
 * (only when that tenant's secret signed it), then answers 200 quickly.
 */
@Slf4j
@RestController
@RequestMapping(WhatsAppWebhookController.PATH)
public class WhatsAppWebhookController {

    public static final String PATH = "/api/v1/public/webhooks/whatsapp";
    static final String PROVIDER = "WHATSAPP";
    static final String TEMPLATE_STATUS = "message_template_status_update";
    static final String ACCOUNT_UPDATE = "account_update";

    private final SignatureVerifier signatures;
    private final ChannelNumberRepository numbers;
    private final WebhookIntake intake;
    private final ObjectMapper json;
    private final WhatsAppCallService calls;
    private final TemplateService templates;

    public WhatsAppWebhookController(SignatureVerifier signatures, ChannelNumberRepository numbers,
                                     WebhookIntake intake, ObjectMapper json, WhatsAppCallService calls,
                                     TemplateService templates) {
        this.signatures = signatures;
        this.numbers = numbers;
        this.intake = intake;
        this.json = json;
        this.calls = calls;
        this.templates = templates;
    }

    @GetMapping(produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> verify(@RequestParam(name = "hub.mode", required = false) String mode,
                                         @RequestParam(name = "hub.verify_token", required = false) String token,
                                         @RequestParam(name = "hub.challenge", required = false) String challenge) {
        if ("subscribe".equals(mode) && challenge != null && signatures.verifyTokenMatches(token)) {
            return ResponseEntity.ok(challenge);
        }
        return ResponseEntity.status(403).build();
    }

    @PostMapping
    public ResponseEntity<Void> receive(@RequestBody byte[] rawBody,
                                        @RequestHeader(value = "X-Hub-Signature-256", required = false) String signature) {
        // Each tenant has its own Meta app secret, and the platform app has one more: a number is accepted only on the signature
        // of the app its number uses (SignatureVerifier.signedFor, docs/plans/23-whatsapp-embedded-signup.md, §6)
        Set<String> signedBy = signatures.tenantsSigned(rawBody, signature);
        if (signedBy.isEmpty()) {
            return ResponseEntity.status(401).build();
        }
        JsonNode root;
        try {
            root = json.readTree(rawBody);
        } catch (Exception e) {
            return ResponseEntity.badRequest().build();
        }
        for (String tenantId : tenantsFor(root)) {
            if (!signedForAll(tenantId, root, signedBy)) {
                // Signed by an app that is not the one this tenant's number uses. Answered 200 like an unowned number, but not silent.
                log.warn("WhatsApp event for tenant {} was not signed by the Meta app its number uses (signers {}); dropped", tenantId, signedBy);
                continue;
            }
            TenantContext.runAs(tenantId, () -> intake.store(PROVIDER, rawBody, WhatsAppInboundJob.TYPE));
            TenantContext.runAs(tenantId, () -> ringNow(root));
        }
        return ResponseEntity.ok().build();
    }

    /**
     * Rings at once for a call (value.calls[]): a call can't wait for the job worker. A failure is logged only; the stored
     * event is applied again by the job. Only this tenant's numbers are taken, as in the job.
     */
    private void ringNow(JsonNode root) {
        String tenant = TenantContext.current().orElse(null);
        for (JsonNode entry : root.path("entry")) {
            for (JsonNode change : entry.path("changes")) {
                JsonNode value = change.path("value");
                String phoneNumberId = value.path("metadata").path("phone_number_id").asText(null);
                if (phoneNumberId == null || (!value.path("calls").isArray() && !value.path("statuses").isArray())) {
                    continue;
                }
                boolean ours = numbers.findById(new ChannelNumberId(PROVIDER, phoneNumberId))
                        .map(n -> n.getTenantId().equals(tenant)).orElse(false);
                if (!ours) {
                    continue;
                }
                for (JsonNode call : value.path("calls")) {
                    try {
                        calls.onWebhook(call, value, phoneNumberId);
                    } catch (RuntimeException e) {
                        log.warn("WhatsApp call event not applied at once, the job will retry: {}", e.getMessage());
                    }
                }
                for (JsonNode status : value.path("statuses")) {
                    if (!"call".equals(status.path("type").asText(""))) {
                        continue; // message statuses wait for the job
                    }
                    try {
                        calls.onStatus(status);
                    } catch (RuntimeException e) {
                        log.warn("WhatsApp call status not applied at once, the job will retry: {}", e.getMessage());
                    }
                }
            }
        }
    }

    /**
     * True when every part of the event that belongs to this tenant is signed by the app it uses: a number by the app of its
     * meta_app, a WABA's template status by the apps of its numbers, and an account_update (always sent by the platform app)
     * by the platform. Parts of the event for other tenants are not judged here.
     */
    private boolean signedForAll(String tenantId, JsonNode root, Set<String> signedBy) {
        for (JsonNode entry : root.path("entry")) {
            for (JsonNode change : entry.path("changes")) {
                String field = change.path("field").asText("");
                if (ACCOUNT_UPDATE.equals(field)) {
                    String waba = entry.path("id").asText("");
                    if (isOwnedBy(templates.tenantForWaba(waba), tenantId) && !signedBy.contains(SignatureVerifier.PLATFORM_SIGNER)) {
                        return false;
                    }
                    continue;
                }
                if (TEMPLATE_STATUS.equals(field)) {
                    String waba = entry.path("id").asText("");
                    if (isOwnedBy(templates.tenantForWaba(waba), tenantId)) {
                        for (String metaApp : templates.metaAppsOfWaba(waba)) {
                            if (!SignatureVerifier.signedFor(metaApp, tenantId, signedBy)) {
                                return false;
                            }
                        }
                    }
                    continue;
                }
                String phoneNumberId = change.path("value").path("metadata").path("phone_number_id").asText(null);
                if (phoneNumberId == null) {
                    continue;
                }
                Optional<ChannelNumber> owner = numbers.findById(new ChannelNumberId(PROVIDER, phoneNumberId));
                if (owner.isPresent() && owner.get().getTenantId().equals(tenantId)
                        && !SignatureVerifier.signedFor(owner.get().getMetaApp(), tenantId, signedBy)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isOwnedBy(Optional<String> owner, String tenantId) {
        return owner.map(tenantId::equals).orElse(false);
    }

    /** The tenants that own the phone_number_ids (or the WABA of a template status or account update) in this event. An event for a number we do not own is logged and dropped. */
    private Set<String> tenantsFor(JsonNode root) {
        Set<String> tenants = new LinkedHashSet<>();
        for (JsonNode entry : root.path("entry")) {
            for (JsonNode change : entry.path("changes")) {
                String field = change.path("field").asText("");
                if (TEMPLATE_STATUS.equals(field) || ACCOUNT_UPDATE.equals(field)) {
                    // A template status or an account update names its WhatsApp Business Account (the entry id), not a phone number
                    templates.tenantForWaba(entry.path("id").asText("")).ifPresent(tenants::add);
                    continue;
                }
                String phoneNumberId = change.path("value").path("metadata").path("phone_number_id").asText(null);
                if (phoneNumberId == null) {
                    continue;
                }
                Optional<ChannelNumber> owner = numbers.findById(new ChannelNumberId(PROVIDER, phoneNumberId));
                if (owner.isPresent()) {
                    tenants.add(owner.get().getTenantId());
                } else {
                    log.warn("WhatsApp event for a phone_number_id this service does not own");
                }
            }
        }
        return tenants;
    }
}
