package com.kvs.crm.inbox.controller;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.InboundMedia;
import com.kvs.crm.web.ApiException;
import com.kvs.crm.web.CurrentUser;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ContentDisposition;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The message thread of a conversation, oldest first. The assigned rep and managers can read it. */
@RestController
@RequestMapping("/api/v1/inbox/conversations")
public class ThreadController {

    private final JdbcTemplate jdbc;
    private final CurrentUser currentUser;
    private final InboundMedia media;

    public ThreadController(JdbcTemplate jdbc, CurrentUser currentUser, InboundMedia media) {
        this.media = media;
        this.jdbc = jdbc;
        this.currentUser = currentUser;
    }

    @GetMapping("/{id}/messages")
    public ResponseEntity<Object> thread(@PathVariable UUID id, Principal principal) {
        requireView(currentUser.require(principal), id);
        List<Map<String, Object>> messages = jdbc.queryForList(
                // flow_media_id: the flow file a bot message carried (plan 24), read at /automation/flows/media/{id}
                // media_state: the customer's file (plan 31), read at /{id}/messages/{messageId}/media when READY. A file with
                // no row yet is waiting for the sweep, or is from before plan 31 and gone from Meta.
                "SELECT m.id, m.sender_type, m.sender_id, m.content_type, m.content_text, "
                        + "COALESCE(f.content_type, m.media_type) AS media_type, m.status, m.created_at, m.ai_generated, "
                        + "CASE WHEN m.media_url LIKE 'flow-media:%' THEN substr(m.media_url, 12) END AS flow_media_id, "
                        + "CASE WHEN m.sender_type = 'customer' AND m.media_url LIKE 'meta-media:%' THEN "
                        + "COALESCE(f.state, CASE WHEN m.created_at < ? THEN 'EXPIRED' ELSE 'PENDING' END) END AS media_state, "
                        + "f.file_name AS media_name, f.size_bytes AS media_size "
                        + "FROM messages m LEFT JOIN message_media f ON f.message_id = m.id "
                        + "WHERE m.conversation_id = ? ORDER BY m.created_at, m.id", Timestamp.from(media.oldestKept()), id);
        return ResponseEntity.ok(messages);
    }

    /**
     * A file the customer sent, for the people who can read the conversation. Written straight to the response: a returned body
     * would be copied into the request log. A type a browser could run as a page is sent as a plain download.
     */
    @GetMapping("/{id}/messages/{messageId}/media")
    public void file(@PathVariable UUID id, @PathVariable UUID messageId, Principal principal, HttpServletResponse response) throws IOException {
        requireView(currentUser.require(principal), id);
        InboundMedia.File file = media.file(id, messageId).orElseThrow(ApiException::notFound);
        response.setContentType(file.contentType());
        response.setContentLength(file.bytes().length);
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Content-Disposition", (file.inline() ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(file.name(), StandardCharsets.UTF_8).build().toString());
        response.getOutputStream().write(file.bytes());
    }

    private void requireView(UserRef caller, UUID id) {
        List<UUID> agents = jdbc.query("SELECT assigned_agent_id FROM conversations WHERE id = ?",
                (rs, i) -> rs.getObject("assigned_agent_id", UUID.class), id);
        if (agents.isEmpty()) {
            throw ApiException.notFound();
        }
        if (!caller.isManager() && !caller.id().equals(agents.get(0))) {
            throw ApiException.notFound(); // not visible to this rep, so not revealed either
        }
    }
}
