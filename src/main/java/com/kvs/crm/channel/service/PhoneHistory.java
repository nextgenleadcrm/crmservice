package com.kvs.crm.channel.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The chats imported from the phone app for one contact (plan 29, §6), read only, newest first, 50 at a time.
 * Shared by the lead and the contact pop-up. A deleted message keeps its place but not its text.
 */
@Service
public class PhoneHistory {

    public record Page(long count, List<Map<String, Object>> items) {
    }

    private final JdbcTemplate jdbc;

    public PhoneHistory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** One page. Pass the time of the oldest row already shown as {@code before} to get the next one. */
    public Page page(UUID contactId, Instant before, int limit) {
        int size = Math.min(Math.max(limit, 1), 50);
        long count = jdbc.queryForObject("SELECT count(*) FROM wa_history_message WHERE contact_id = ?", Long.class, contactId);
        Timestamp cursor = before == null ? null : Timestamp.from(before);
        List<Map<String, Object>> items = new ArrayList<>(jdbc.query(
                "SELECT id, direction, sent_at, content_type, "
                        + "CASE WHEN deleted_at IS NULL THEN content_text END AS content_text, "
                        + "CASE WHEN deleted_at IS NULL THEN media_id END AS media_id, edited_at, deleted_at "
                        + "FROM wa_history_message WHERE contact_id = ? AND (?::timestamptz IS NULL OR sent_at < ?::timestamptz) "
                        + "ORDER BY sent_at DESC LIMIT ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("direction", rs.getString("direction"));
                    m.put("sentAt", rs.getTimestamp("sent_at").toInstant());
                    m.put("contentType", rs.getString("content_type"));
                    m.put("contentText", rs.getString("content_text"));
                    m.put("mediaId", rs.getString("media_id"));
                    m.put("editedAt", rs.getTimestamp("edited_at") == null ? null : rs.getTimestamp("edited_at").toInstant());
                    m.put("deletedAt", rs.getTimestamp("deleted_at") == null ? null : rs.getTimestamp("deleted_at").toInstant());
                    return m;
                },
                contactId, cursor, cursor, size));
        return new Page(count, items);
    }
}
