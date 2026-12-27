package com.kvs.crm.sales.service;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/**
 * The call-backs of a lead: the CALLBACK rows of the task table, made for a missed phone or WhatsApp call and for a call
 * the customer allowed in a flow. While one is open, the lead row says callbackAt and both apps list it under Tasks. It is
 * done when a person replies or a call is answered after it, or when someone presses Done (a call from their own phone is
 * not recorded here). Messages of the bot, a flow or the AI leave it open.
 */
@Component
public class CallbackTasks {

    private final JdbcTemplate jdbc;
    private final LeadAccess access;

    public CallbackTasks(JdbcTemplate jdbc, LeadAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    /** The customer was answered or called at {@code at}: the lead's call-backs made up to then are done */
    public void answered(UUID dealId, Instant at) {
        close(dealId, at);
    }

    /** The Done button. Returns when it was done, which {@link #undo} takes to bring the call-back back. */
    @Transactional
    public Instant done(UserRef caller, UUID dealId, Instant now) {
        access.requireView(caller, dealId);
        // To the millisecond, so the time the app sends back for Undo is the time that was stored
        Instant at = now.truncatedTo(ChronoUnit.MILLIS);
        if (close(dealId, at) == 0) {
            // A call lead nobody answered and with no missed-call row is listed too (LeadQueryService): a done row ends that
            jdbc.update("INSERT INTO task (tenant_id, deal_id, owner_id, type, due_at, created_at, done_at) "
                    + "SELECT d.tenant_id, d.id, d.assigned_to, 'CALLBACK', d.created_at, d.created_at, ? FROM deals d "
                    + "WHERE d.id = ? AND upper(d.channel) = 'CALL' AND d.first_response_at IS NULL "
                    + "AND NOT EXISTS (SELECT 1 FROM task t WHERE t.deal_id = d.id AND t.type = 'CALLBACK')", Timestamp.from(at), dealId);
        }
        return at;
    }

    /** Opens again the call-backs that one Done closed */
    @Transactional
    public void undo(UserRef caller, UUID dealId, Instant doneAt) {
        access.requireView(caller, dealId);
        jdbc.update("UPDATE task SET done_at = NULL WHERE deal_id = ? AND type = 'CALLBACK' AND done_at = ?",
                dealId, Timestamp.from(doneAt));
    }

    private int close(UUID dealId, Instant at) {
        Timestamp until = Timestamp.from(at);
        return jdbc.update("UPDATE task SET done_at = ? WHERE deal_id = ? AND type = 'CALLBACK' AND done_at IS NULL AND created_at <= ?",
                until, dealId, until);
    }
}
