package com.kvs.crm.channel.service;

import com.kvs.core.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.UUID;

/**
 * One customer's messages, calls and flow answers are applied one at a time: each takes this lock for its transaction.
 * Advisory locks are database-wide, so the tenant is part of the key.
 */
public final class SenderLock {

    private SenderLock() {
    }

    /** @param sender what Meta sends: the phone's digits, or the user id of a customer who hides the number */
    public static void take(JdbcTemplate jdbc, String sender) {
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> null, tenant + ":" + sender);
    }

    /** For work that starts from the contact. Meta may name this customer either way, so both keys are taken. */
    public static void take(JdbcTemplate jdbc, UUID contactId) {
        Map<String, Object> contact = jdbc.queryForMap("SELECT phone_normalized, wa_user_id FROM contacts WHERE id = ?", contactId);
        for (String column : new String[]{"phone_normalized", "wa_user_id"}) {
            String sender = (String) contact.get(column);
            if (sender != null && !sender.isBlank()) {
                take(jdbc, sender);
            }
        }
    }
}
