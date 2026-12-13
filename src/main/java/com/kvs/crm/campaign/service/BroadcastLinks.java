package com.kvs.crm.campaign.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What other pages show about broadcasts (docs/plans/17-broadcasts.md, web app): the broadcast a lead came from, and a
 * contact's latest broadcasts. The lead and contact queries call it, so only the campaign package reads campaign tables.
 */
@Service
public class BroadcastLinks {

    private final JdbcTemplate jdbc;

    public BroadcastLinks(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The broadcast whose reply opened this lead ({@code {id, name}}), or null. Reps see it too: it names no customer. */
    public Map<String, Object> forLead(UUID dealId) {
        List<Map<String, Object>> rows = jdbc.query("SELECT b.id, b.name FROM deals d JOIN broadcast b "
                        + "ON d.source = ? || b.id::text WHERE d.id = ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("name", rs.getString("name"));
                    return m;
                }, BroadcastStatusListener.SOURCE_PREFIX, dealId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** The contact's latest broadcasts, newest first: name, how far the message got, when it went and was answered */
    public List<Map<String, Object>> recentForContact(UUID contactId, int limit) {
        return jdbc.query("SELECT b.id, b.name, br.status, br.sent_at, br.replied_at, br.created_at FROM broadcast_recipient br "
                        + "JOIN broadcast b ON b.id = br.broadcast_id WHERE br.contact_id = ? ORDER BY br.created_at DESC LIMIT ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("broadcastId", rs.getObject("id", UUID.class));
                    m.put("name", rs.getString("name"));
                    m.put("status", rs.getString("status"));
                    m.put("sentAt", instant(rs.getTimestamp("sent_at")));
                    m.put("repliedAt", instant(rs.getTimestamp("replied_at")));
                    m.put("createdAt", instant(rs.getTimestamp("created_at")));
                    return m;
                }, contactId, limit);
    }

    private static java.time.Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
