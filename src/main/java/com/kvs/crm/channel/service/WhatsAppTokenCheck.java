package com.kvs.crm.channel.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.kvs.core.tenancy.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * The daily check of every Embedded Signup token (docs/plans/23-whatsapp-embedded-signup.md, §7). For each connected EMBEDDED
 * number it calls debug_token with the platform's app token:
 * <ul>
 *   <li>valid, with the two scopes and our app: the expiry is stored, and an alert is raised 14 days and again 3 days before it;</li>
 *   <li>invalid, from another app, or without the scopes: the number is marked disconnected (token_invalid) and an alert asks for Reconnect.</li>
 * </ul>
 * A Meta error on one number is logged and changes nothing (it may be temporary), and the other numbers are still checked.
 * The renewal is Reconnect (the same sign-up), never a refresh. Runs inside the tenant's context (the job).
 */
@Slf4j
@Component
public class WhatsAppTokenCheck {

    static final String STEP_DEBUG = "token_check";
    static final List<String> SCOPES = List.of("whatsapp_business_management", "whatsapp_business_messaging");
    static final Duration SESSION_KEEP = Duration.ofDays(1);
    static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy");

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final MetaGraph graph;
    private final MetaPlatformApp platform;
    private final IntegrationAlerts alerts;
    private final Clock clock;

    public WhatsAppTokenCheck(JdbcTemplate jdbc, SecretCipher cipher, MetaGraph graph, MetaPlatformApp platform,
                              IntegrationAlerts alerts, Clock clock) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.graph = graph;
        this.platform = platform;
        this.alerts = alerts;
        this.clock = clock;
    }

    /** What one run did: numbers checked, numbers found unusable, numbers Meta could not answer for. */
    public record Summary(int checked, int unusable, int failed) {
    }

    /** Checks every connected EMBEDDED number of the current tenant, then deletes sign-up sessions past their keep time. */
    public Summary checkTenant() {
        Instant now = clock.instant();
        String tenantId = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        int checked = 0;
        int unusable = 0;
        int failed = 0;
        if (platform.enabled()) {
            List<Row> rows = jdbc.query(
                    "SELECT phone_number_id, label, display_phone, access_token_enc FROM whatsapp_config "
                            + "WHERE token_source = 'EMBEDDED' AND disconnected_at IS NULL",
                    (rs, i) -> new Row(rs.getString("phone_number_id"), rs.getString("label"), rs.getString("display_phone"),
                            rs.getString("access_token_enc")));
            for (Row row : rows) {
                try {
                    JsonNode debug = graph.debugToken(STEP_DEBUG, platform.appId(), platform.appSecret(),
                            cipher.decrypt(row.accessTokenEnc()));
                    checked++;
                    if (!usable(debug, platform.appId())) {
                        unusable++;
                        markUnusable(tenantId, row, now);
                    } else {
                        recordExpiry(tenantId, row, debug, now);
                    }
                } catch (MetaCallException e) {
                    failed++;
                    log.warn("Token check failed for {} (tenant {}): step {}, code {}", row.phoneNumberId(), tenantId,
                            e.error().step(), e.error().code());
                }
            }
        }
        jdbc.update("DELETE FROM embedded_signup_session WHERE expires_at < ?", Timestamp.from(now.minus(SESSION_KEEP)));
        log.info("WhatsApp token check for tenant {}: {} checked, {} unusable, {} not answered", tenantId, checked, unusable, failed);
        return new Summary(checked, unusable, failed);
    }

    /** Valid, issued to our app, and still with both scopes. Shared with the on-demand test of a number. */
    static boolean usable(JsonNode debug, String appId) {
        if (!debug.path("is_valid").asBoolean(false)) return false;
        if (!appId.equals(debug.path("app_id").asText(""))) return false;
        List<String> scopes = new ArrayList<>();
        debug.path("scopes").forEach(s -> scopes.add(s.asText()));
        return scopes.containsAll(SCOPES);
    }

    private void markUnusable(String tenantId, Row row, Instant now) {
        jdbc.update("UPDATE whatsapp_config SET token_checked_at = ?, disconnected_at = ?, disconnect_reason = 'token_invalid' "
                + "WHERE phone_number_id = ?", ts(now), ts(now), row.phoneNumberId());
        alerts.raise(tenantId, "WhatsApp access for " + name(row) + " stopped working. Reconnect it in Settings.");
        log.warn("WhatsApp token for {} is no longer usable (tenant {}): marked disconnected", row.phoneNumberId(), tenantId);
    }

    private void recordExpiry(String tenantId, Row row, JsonNode debug, Instant now) {
        long expiresAt = debug.path("expires_at").asLong(0);
        Instant expires = expiresAt > 0 ? Instant.ofEpochSecond(expiresAt) : null;
        jdbc.update("UPDATE whatsapp_config SET token_checked_at = ?, token_expires_at = ? WHERE phone_number_id = ?",
                ts(now), ts(expires), row.phoneNumberId());
        if (expires == null) return;
        Duration left = Duration.between(now, expires);
        String when = expires.atZone(ZONE).toLocalDate().format(DAY);
        if (left.compareTo(Duration.ofDays(3)) <= 0) {
            alerts.raise(tenantId, "WhatsApp access for " + name(row) + " expires in 3 days (on " + when + "). Reconnect it in Settings.");
        } else if (left.compareTo(Duration.ofDays(14)) <= 0) {
            alerts.raise(tenantId, "WhatsApp access for " + name(row) + " expires in 14 days (on " + when + "). Reconnect it in Settings.");
        }
    }

    private static String name(Row row) {
        if (row.label() != null && !row.label().isBlank()) return row.label();
        return row.displayPhone() != null ? row.displayPhone() : row.phoneNumberId();
    }

    private static Timestamp ts(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private record Row(String phoneNumberId, String label, String displayPhone, String accessTokenEnc) {
    }
}
