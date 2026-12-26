package com.kvs.crm.sales.entity;

import com.kvs.crm.config.TenantOwnedEntity;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** A lead is a deal in the LEADS pipeline. */
@Entity
@Table(name = "deals")
@Getter
@Setter
@NoArgsConstructor
public class Deal extends TenantOwnedEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "pipeline_id", nullable = false)
    private UUID pipelineId;

    @Column(name = "stage_id", nullable = false)
    private UUID stageId;

    @Column(name = "contact_id", nullable = false)
    private UUID contactId;

    @Column(name = "conversation_id")
    private UUID conversationId;

    /** The lead's branch: its doctor, appointments and reports. It does not pick the rep, entryNumber does (plan 35). */
    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    /** The WhatsApp phone_number_id, or the ExoPhone in E.164, the lead came in on */
    @Column(name = "entry_number")
    private String entryNumber;

    @Column(nullable = false)
    private String title;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal value = BigDecimal.ZERO;

    @Column(nullable = false)
    private String currency = "INR";

    private String notes;

    @Column(nullable = false)
    private String status = "open";

    /** The owner. Null means the lead is queued (routing sets it). */
    @Column(name = "assigned_to")
    private UUID assignedTo;

    @Column(nullable = false)
    private String channel;

    /** For example 'ctwa_ad:<ad_id>' from a click-to-WhatsApp ad */
    private String source;

    /** Skill code of the product the lead asked about */
    private String product;

    @Column(name = "lost_reason")
    private String lostReason;

    @Column(name = "first_response_at")
    private Instant firstResponseAt;

    @Column(name = "next_follow_up_at")
    private Instant nextFollowUpAt;

    @Column(name = "closed_at")
    private Instant closedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    /** Optimistic locking, as in wacrm */
    @Version
    @Column(nullable = false)
    private int version;
}
