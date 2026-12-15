package com.kvs.crm.channel.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.kvs.crm.notification.service.LiveEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Applies an account_update from Meta (docs/plans/23-whatsapp-embedded-signup.md, §6). The platform app sends it when a business
 * removes the app from its WhatsApp account (PARTNER_REMOVED, PARTNER_APP_UNINSTALLED). The tenant's Embedded Signup numbers on
 * that account are marked disconnected, and its managers get an alert to reconnect. Runs inside the tenant's context (the job).
 *
 * <p>Only numbers that came through Embedded Signup (token_source EMBEDDED) are touched: a manual number is not the platform's to disconnect.
 */
@Slf4j
@Component
public class WhatsAppAccountUpdates {

    static final String PARTNER_REMOVED = "PARTNER_REMOVED";
    static final String PARTNER_APP_UNINSTALLED = "PARTNER_APP_UNINSTALLED";
    static final String RECONNECT_MESSAGE = "WhatsApp disconnected in Meta. Reconnect in Settings.";

    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher events;

    public WhatsAppAccountUpdates(JdbcTemplate jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    /**
     * Applies one account_update change. Returns how many numbers were newly marked disconnected. Other events (PARTNER_ADDED,
     * ACCOUNT_OFFBOARDED, ...) are logged only: the connect already did its work, and the rest waits for a later release.
     */
    public int apply(String tenantId, JsonNode value, String entryWabaId) {
        String event = value.path("event").asText("");
        String wabaId = value.path("waba_info").path("waba_id").asText(entryWabaId);
        if (!PARTNER_REMOVED.equals(event) && !PARTNER_APP_UNINSTALLED.equals(event)) {
            log.info("WhatsApp account update {} for a WABA of tenant {}: logged only", event, tenantId);
            return 0;
        }
        int marked = jdbc.update(
                "UPDATE whatsapp_config SET disconnected_at = now(), disconnect_reason = ? "
                        + "WHERE waba_id = ? AND token_source = 'EMBEDDED' AND disconnected_at IS NULL",
                event.toLowerCase(), wabaId);
        if (marked > 0) {
            log.warn("WhatsApp removed from Meta ({}) for tenant {}: {} number(s) marked disconnected", event, tenantId, marked);
            raiseAlert(tenantId);
        }
        return marked;
    }

    private void raiseAlert(String tenantId) {
        int inserted = jdbc.update(
                "INSERT INTO alert (tenant_id, type, message, created_at) "
                        + "SELECT ?, 'INTEGRATION_ERROR', ?, now() "
                        + "WHERE NOT EXISTS (SELECT 1 FROM alert WHERE message = ? AND acked_at IS NULL)",
                tenantId, RECONNECT_MESSAGE, RECONNECT_MESSAGE);
        if (inserted > 0) {
            events.publishEvent(LiveEvent.toManagers(tenantId, "alert.created",
                    Map.of("type", "INTEGRATION_ERROR", "message", RECONNECT_MESSAGE)));
        }
    }
}
