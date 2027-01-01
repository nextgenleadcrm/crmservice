package com.kvs.crm.routing.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/**
 * One online rep as the routing engine sees them right now. Skills are "TYPE:code", such as "LANGUAGE:hi".
 *
 * <p>{@code limited} is false for an admin who takes leads (docs/plans/43-single-admin.md, §7.3): the open-lead limit and the
 * hourly cap do not apply to them, but their load still decides who is next.
 */
public record RepLoad(UUID userId, int maxActiveLeads, BigDecimal weight, int activeLeads, int newLastHour,
                      int maxNewPerHour, Instant lastAssignedAt, Set<String> skills, boolean inShift, boolean limited) {

    /** A rep: the limits apply */
    public RepLoad(UUID userId, int maxActiveLeads, BigDecimal weight, int activeLeads, int newLastHour,
                   int maxNewPerHour, Instant lastAssignedAt, Set<String> skills, boolean inShift) {
        this(userId, maxActiveLeads, weight, activeLeads, newLastHour, maxNewPerHour, lastAssignedAt, skills, inShift, true);
    }

    /** max_active_leads x weight: a trainee at weight 0.5 with max 30 has capacity 15 */
    public double capacity() {
        return maxActiveLeads * weight.doubleValue();
    }

    /** active leads over capacity: 0.0 is idle, 1.0 is full */
    public double loadScore() {
        return activeLeads / capacity();
    }

    public boolean underCapacity() {
        return !limited || activeLeads < capacity();
    }

    public boolean underHourlyCap() {
        return !limited || newLastHour < maxNewPerHour;
    }

    /** A null requirement means the lead does not need that skill */
    public boolean hasSkills(String language, String product) {
        return (language == null || skills.contains("LANGUAGE:" + language))
                && (product == null || skills.contains("PRODUCT:" + product));
    }
}
