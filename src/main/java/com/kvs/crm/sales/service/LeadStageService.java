package com.kvs.crm.sales.service;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.QueueDrain;
import com.kvs.crm.web.ApiException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Changes a lead's stage, status, lost reason and details, with the server-side rules from the API doc:
 * New -> Contacted -> Qualified -> Follow-up <-> Qualified; won or lost from any open stage; won and lost are final,
 * and a manager may reopen a lead to Follow-up.
 */
@Service
public class LeadStageService {

    static final Map<String, Set<String>> NEXT_STAGES = Map.of(
            "NEW", Set.of("CONTACTED"),
            "CONTACTED", Set.of("QUALIFIED"),
            "QUALIFIED", Set.of("FOLLOW_UP"),
            "FOLLOW_UP", Set.of("QUALIFIED"));

    /** Fields to change. Null means leave as it is, so the follow-up date is taken away by clearFollowUp. */
    public record Patch(String stage, String status, String lostReason, BigDecimal value, String product,
                        Instant nextFollowUpAt, String notes, Integer version, boolean clearFollowUp) {

        public Patch(String stage, String status, String lostReason, BigDecimal value, String product,
                     Instant nextFollowUpAt, String notes, Integer version) {
            this(stage, status, lostReason, value, product, nextFollowUpAt, notes, version, false);
        }
    }

    private record Current(String status, String stage, int version) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final QueueDrain drain;
    private final ApplicationEventPublisher events;
    private final LeadTypeSettings leadTypes;

    public LeadStageService(JdbcTemplate jdbc, LeadAccess access, QueueDrain drain, ApplicationEventPublisher events,
                            LeadTypeSettings leadTypes) {
        this.leadTypes = leadTypes;
        this.jdbc = jdbc;
        this.access = access;
        this.drain = drain;
        this.events = events;
    }

    @Transactional
    public void patch(UserRef caller, UUID dealId, Patch p, Instant now) {
        access.requireView(caller, dealId);
        if (p.clearFollowUp() && p.nextFollowUpAt() != null) {
            throw ApiException.badRequest("follow_up_both", "Send a follow-up date or clearFollowUp, not both");
        }
        Current current = jdbc.queryForObject(
                "SELECT d.status, d.version, s.code AS stage FROM deals d JOIN pipeline_stages s ON s.id = d.stage_id WHERE d.id = ?",
                (rs, i) -> new Current(rs.getString("status"), rs.getString("stage"), rs.getInt("version")), dealId);
        if (p.version() != null && p.version() != current.version()) {
            throw ApiException.conflict("version_conflict", "The lead changed since you opened it. Reload and try again.");
        }

        String status = current.status();
        String stage = current.stage();
        String lostReason = null;
        boolean reopened = false;
        boolean closing = false;

        if (p.status() != null) {
            switch (p.status()) {
                case "won" -> {
                    requireOpen(status);
                    status = "won";
                    closing = true;
                }
                case "lost" -> {
                    requireOpen(status);
                    if (p.lostReason() == null || p.lostReason().isBlank()) {
                        throw ApiException.badRequest("lost_reason_required", "A lost reason is required");
                    }
                    if (!knownLostReason(p.lostReason())) {
                        throw ApiException.badRequest("unknown_lost_reason", "Unknown lost reason: " + p.lostReason());
                    }
                    status = "lost";
                    lostReason = p.lostReason();
                    closing = true;
                }
                case "open" -> {
                    if (!caller.isManager()) {
                        throw ApiException.forbidden("managers_only", "Only a manager can reopen a lead");
                    }
                    if ("open".equals(status)) {
                        throw ApiException.conflict("already_open", "The lead is already open");
                    }
                    status = "open";
                    stage = "FOLLOW_UP";
                    reopened = true;
                }
                default -> throw ApiException.badRequest("bad_status", "status must be won, lost or open");
            }
        }

        if (p.stage() != null && !p.stage().equals(stage)) {
            if (reopened) {
                throw ApiException.badRequest("reopen_stage", "A reopened lead goes to Follow-up");
            }
            if (!"open".equals(status)) {
                throw ApiException.conflict("lead_closed", "A won or lost lead cannot change stage. A manager can reopen it.");
            }
            Set<String> allowed = NEXT_STAGES.getOrDefault(stage, Set.of());
            if (!allowed.contains(p.stage())) {
                throw ApiException.conflict("bad_transition", stage + " cannot move to " + p.stage());
            }
            stage = p.stage();
        }

        UUID stageId = stageId(stage);
        Timestamp at = Timestamp.from(now);
        int updated;
        try {
            updated = jdbc.update(
                    "UPDATE deals SET status = ?, stage_id = ?, lost_reason = ?, "
                            + "closed_at = CASE WHEN CAST(? AS boolean) THEN CAST(? AS timestamptz) ELSE NULL END, "
                            + "value = COALESCE(?, value), product = COALESCE(?, product), notes = COALESCE(?, notes), "
                            + "next_follow_up_at = CASE WHEN CAST(? AS boolean) THEN NULL ELSE COALESCE(CAST(? AS timestamptz), next_follow_up_at) END, "
                            + "version = version + 1, updated_at = ? "
                            + "WHERE id = ? AND version = ?",
                    status, stageId, lostReason, closing, at,
                    p.value(), p.product(), p.notes(), p.clearFollowUp(), p.nextFollowUpAt() == null ? null : Timestamp.from(p.nextFollowUpAt()),
                    at, dealId, current.version());
        } catch (DuplicateKeyException e) {
            // ux_deals_one_open_per_contact: only a reopen can hit it. The index decides, so a lead opened meanwhile counts too
            throw ApiException.conflict("open_lead_exists", "This customer already has an open lead at this branch.");
        }
        if (updated == 0) {
            throw ApiException.conflict("version_conflict", "The lead changed since you opened it. Reload and try again.");
        }
        if (reopened || "open".equals(status)) {
            return;
        }
        if ("lost".equals(status)) {
            // Listeners run after the commit: the booking package cancels the lead's appointments and tells the customer
            events.publishEvent(new LeadLost(dealId));
        }
        if (closing) {
            // Closing clears the first-reply clock and the queue entry, and frees the queue for the next lead
            jdbc.update("UPDATE lead_routing SET sla_due_at = NULL, queued_at = NULL WHERE deal_id = ?", dealId);
            drain.drain(now);
        }
    }

    /**
     * The details of a product lead: how many, the size, and where to deliver. All three are written, so null clears one.
     * Only an open lead can change them.
     */
    @Transactional
    public void setOrder(UserRef caller, UUID dealId, Integer quantity, String size, String deliveryAddress, Instant now) {
        setOrder(caller, dealId, quantity, size, deliveryAddress, null, now);
    }

    /** As above. A version that is not the lead's is refused, as in patch; null is not checked. */
    @Transactional
    public void setOrder(UserRef caller, UUID dealId, Integer quantity, String size, String deliveryAddress, Integer version, Instant now) {
        access.requireView(caller, dealId);
        // The row lock keeps the version as it was read until the update
        if (version != null && !version.equals(jdbc.queryForObject("SELECT version FROM deals WHERE id = ? FOR UPDATE", Integer.class, dealId))) {
            throw ApiException.conflict("version_conflict", "The lead changed since you opened it. Reload and try again.");
        }
        leadTypes.requireBuy();
        if (quantity != null && (quantity < 1 || quantity > 9999)) {
            throw ApiException.badRequest("quantity_range", "The quantity is 1 to 9999.");
        }
        String sizeText = blankToNull(size);
        if (sizeText != null && sizeText.length() > 40) {
            throw ApiException.badRequest("size_too_long", "The size is up to 40 characters.");
        }
        String address = blankToNull(deliveryAddress);
        if (address != null && address.length() > 300) {
            throw ApiException.badRequest("address_too_long", "The delivery address is up to 300 characters.");
        }
        int updated = jdbc.update("UPDATE deals SET quantity = ?, size = ?, delivery_address = ?, version = version + 1, updated_at = ? "
                + "WHERE id = ? AND status = 'open'", quantity, sizeText, address, Timestamp.from(now), dealId);
        if (updated == 0) {
            throw ApiException.conflict("lead_closed", "Only an open lead can change its order.");
        }
    }

    /**
     * Copies the lead's delivery address onto its customer's contact, so the customer's next lead can start from it.
     * The lead keeps its own address. Refused when the lead has no address.
     */
    @Transactional
    public void saveAddressToContact(UserRef caller, UUID dealId, Instant now) {
        access.requireView(caller, dealId);
        leadTypes.requireBuy();
        String address = jdbc.queryForObject("SELECT delivery_address FROM deals WHERE id = ?", String.class, dealId);
        if (address == null || address.isBlank()) {
            throw ApiException.badRequest("no_address", "Add a delivery address to the lead first.");
        }
        jdbc.update("UPDATE contacts SET delivery_address = ?, updated_at = ? "
                + "WHERE id = (SELECT contact_id FROM deals WHERE id = ?)", address, Timestamp.from(now), dealId);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private void requireOpen(String status) {
        if (!"open".equals(status)) {
            throw ApiException.conflict("lead_closed", "This lead is already " + status);
        }
    }

    private boolean knownLostReason(String code) {
        Boolean known = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM lost_reason WHERE code = ?)", Boolean.class, code);
        return Boolean.TRUE.equals(known);
    }

    private UUID stageId(String code) {
        return jdbc.queryForObject(
                "SELECT s.id FROM pipeline_stages s JOIN pipelines p ON p.id = s.pipeline_id "
                        + "WHERE p.code = 'LEADS' AND s.code = ?", UUID.class, code);
    }
}
