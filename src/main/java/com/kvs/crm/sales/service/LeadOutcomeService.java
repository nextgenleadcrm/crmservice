package com.kvs.crm.sales.service;

import com.kvs.crm.routing.service.QueueDrain;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * Lead changes that come from appointments (booking package). They have no signed-in caller, so they skip the
 * manager rules of LeadStageService. Each one does nothing to a lead that is already won or lost.
 */
@Service
public class LeadOutcomeService {

    private final JdbcTemplate jdbc;
    private final QueueDrain drain;

    public LeadOutcomeService(JdbcTemplate jdbc, QueueDrain drain) {
        this.jdbc = jdbc;
        this.drain = drain;
    }

    /** A slot was booked: the lead becomes Qualified (from New or Contacted) and its follow-up is the slot */
    @Transactional
    public void appointmentBooked(UUID dealId, String speciality, Instant slotAt, Instant now) {
        Timestamp at = Timestamp.from(now);
        jdbc.update("UPDATE deals SET next_follow_up_at = ?, product = COALESCE(product, ?), version = version + 1, updated_at = ? "
                + "WHERE id = ? AND status = 'open'", Timestamp.from(slotAt), speciality, at, dealId);
        jdbc.update("UPDATE deals d SET stage_id = (SELECT s.id FROM pipeline_stages s "
                + "WHERE s.pipeline_id = d.pipeline_id AND s.code = 'QUALIFIED'), version = version + 1, updated_at = ? "
                + "WHERE d.id = ? AND d.status = 'open' AND EXISTS (SELECT 1 FROM pipeline_stages s "
                + "WHERE s.id = d.stage_id AND s.code IN ('NEW','CONTACTED'))", at, dealId);
    }

    /**
     * The customer missed or cancelled the slot: the lead goes to Follow-up with a task for its owner. Both apps build
     * their Tasks list from the follow-up date, not from the task table, so the date becomes now. When the lead has
     * another visit still to come ({@code rebooked}), the date is left alone.
     */
    @Transactional
    public void needsRebook(UUID dealId, boolean rebooked, Instant now) {
        Timestamp at = Timestamp.from(now);
        int moved = jdbc.update("UPDATE deals d SET stage_id = (SELECT s.id FROM pipeline_stages s "
                + "WHERE s.pipeline_id = d.pipeline_id AND s.code = 'FOLLOW_UP'), "
                + "next_follow_up_at = CASE WHEN CAST(? AS boolean) THEN next_follow_up_at ELSE CAST(? AS timestamptz) END, "
                + "version = version + 1, updated_at = ? "
                + "WHERE d.id = ? AND d.status = 'open'", rebooked, at, at, dealId);
        if (moved > 0) {
            jdbc.update("INSERT INTO task (tenant_id, deal_id, owner_id, type, due_at) "
                    + "SELECT tenant_id, id, assigned_to, 'FOLLOW_UP', ? FROM deals WHERE id = ?", at, dealId);
        }
    }

    /** The visit was attended: the lead is won, and takes the doctor's fee as its value unless a value is already set */
    @Transactional
    public void converted(UUID dealId, BigDecimal fee, Instant now) {
        Timestamp at = Timestamp.from(now);
        int won = jdbc.update("UPDATE deals SET status = 'won', closed_at = ?, "
                + "value = CASE WHEN value = 0 AND CAST(? AS numeric) IS NOT NULL THEN CAST(? AS numeric) ELSE value END, "
                + "version = version + 1, updated_at = ? WHERE id = ? AND status = 'open'",
                at, fee, fee, at, dealId);
        if (won > 0) {
            jdbc.update("UPDATE lead_routing SET sla_due_at = NULL, queued_at = NULL WHERE deal_id = ?", dealId);
            drain.drain(now);
        }
    }
}
