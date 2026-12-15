package com.kvs.crm.channel.job;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.messaging.JobContext;
import com.kvs.core.messaging.JobFailedException;
import com.kvs.core.messaging.JobHandler;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.channel.entity.WebhookEvent;
import com.kvs.crm.channel.repo.WebhookEventRepository;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.channel.service.WhatsAppAccountUpdates;
import com.kvs.crm.channel.service.WhatsAppInboundProcessor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Runs channel.whatsapp-inbound: reads the stored webhook event and applies each message and status in it. */
@Slf4j
@Component
public class WhatsAppInboundJob implements JobHandler {

    public static final String TYPE = "channel.whatsapp-inbound";

    public record Payload(String eventId) {
    }

    private final WebhookEventRepository events;
    private final WhatsAppInboundProcessor processor;
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;

    public WhatsAppInboundJob(WebhookEventRepository events, WhatsAppInboundProcessor processor, ObjectMapper json,
                              JdbcTemplate jdbc, com.kvs.crm.inbox.service.WhatsAppCallService calls,
                              TemplateService templates, WhatsAppAccountUpdates accountUpdates,
                              com.kvs.crm.channel.service.CoexistenceEvents coexistence) {
        this.accountUpdates = accountUpdates;
        this.coexistence = coexistence;
        this.events = events;
        this.processor = processor;
        this.json = json;
        this.jdbc = jdbc;
        this.calls = calls;
        this.templates = templates;
    }

    private final com.kvs.crm.inbox.service.WhatsAppCallService calls;
    private final TemplateService templates;
    private final WhatsAppAccountUpdates accountUpdates;
    private final com.kvs.crm.channel.service.CoexistenceEvents coexistence;

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void run(JobContext job) throws Exception {
        UUID eventId = UUID.fromString(job.payload(Payload.class).eventId());
        WebhookEvent event = events.findById(eventId)
                .orElseThrow(() -> new JobFailedException("Webhook event not found", false));
        if (event.getProcessedAt() != null) {
            return; // an earlier attempt already applied it
        }
        JsonNode root;
        try {
            root = json.readTree(event.getPayload());
        } catch (Exception e) {
            event.setError("Stored payload is not JSON");
            events.save(event);
            throw new JobFailedException("Stored payload is not JSON", false, e);
        }
        try {
            for (JsonNode entry : root.path("entry")) {
                for (JsonNode change : entry.path("changes")) {
                    JsonNode value = change.path("value");
                    if ("message_template_status_update".equals(change.path("field").asText(""))) {
                        // Found by Meta's template id within this tenant's rows, so no other tenant's template matches
                        templates.onWebhook(entry.path("id").asText(""), value);
                        continue;
                    }
                    if ("account_update".equals(change.path("field").asText(""))) {
                        // Names its WABA, not a phone number: the tenant owns the WABA (checked by the webhook before this job)
                        accountUpdates.apply(tenantId(), value, entry.path("id").asText(""));
                        continue;
                    }
                    if (com.kvs.crm.channel.service.CoexistenceEvents.FIELDS.contains(change.path("field").asText(""))) {
                        // Past chats, the phone's contacts and the messages it sends (plan 29, §4): only for a coexistence number of this tenant
                        String coexPnid = value.path("metadata").path("phone_number_id").asText(null);
                        if (coexPnid == null || !ownsNumber(coexPnid) || !coexistence.isCoexistence(coexPnid)) {
                            log.warn("{} event without a coexistence number of this tenant: dropped", change.path("field").asText(""));
                            continue;
                        }
                        coexistence.apply(change.path("field").asText(""), coexPnid, value);
                        continue;
                    }
                    String phoneNumberId = value.path("metadata").path("phone_number_id").asText(null);
                    if (phoneNumberId != null && !ownsNumber(phoneNumberId)) {
                        // One delivery can carry several numbers, and the job runs once per tenant that owns one of them.
                        // A change for a number this tenant does not own is another tenant's: skip it here.
                        continue;
                    }
                    Map<String, String> names = profileNames(value);
                    for (JsonNode message : value.path("messages")) {
                        processor.inbound(message, names.get(message.path("from").asText()), phoneNumberId);
                    }
                    for (JsonNode call : value.path("calls")) {
                        calls.onWebhook(call, value, phoneNumberId);
                    }
                    for (JsonNode status : value.path("statuses")) {
                        if ("call".equals(status.path("type").asText(""))) {
                            calls.onStatus(status);
                            continue;
                        }
                        processor.status(status);
                    }
                }
            }
        } catch (Exception e) {
            // Keep the error on the event for the operator. The job retries, and duplicates make a retry safe.
            event.setError(truncate(e.getClass().getSimpleName()));
            events.save(event);
            throw e;
        }
        event.setProcessedAt(Instant.now());
        event.setError(null);
        events.save(event);
    }

    /** Profile names by WhatsApp ID, from the contacts array of the same change */
    private static Map<String, String> profileNames(JsonNode value) {
        Map<String, String> names = new HashMap<>();
        for (JsonNode contact : value.path("contacts")) {
            String waId = contact.path("wa_id").asText(null);
            String name = contact.path("profile").path("name").asText(null);
            if (waId != null && name != null) {
                names.put(waId, name);
            }
        }
        return names;
    }

    private static String truncate(String s) {
        return s.length() > 500 ? s.substring(0, 500) : s;
    }

    private static String tenantId() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }

    /** True when the current tenant owns this WhatsApp number (common.channel_number). */
    private boolean ownsNumber(String phoneNumberId) {
        String tenant = TenantContext.current().orElse(null);
        Integer n = jdbc.queryForObject("SELECT count(*) FROM common.channel_number WHERE provider = 'WHATSAPP' AND external_id = ? AND tenant_id = ?",
                Integer.class, phoneNumberId, tenant);
        return n != null && n > 0;
    }
}
