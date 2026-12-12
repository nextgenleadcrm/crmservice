package com.kvs.crm.inbox.controller;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The message thread of a conversation, oldest first. The assigned rep and managers can read it. */
@RestController
@RequestMapping("/api/v1/inbox/conversations")
public class ThreadController {

    private final JdbcTemplate jdbc;
    private final CurrentUser currentUser;

    public ThreadController(JdbcTemplate jdbc, CurrentUser currentUser) {
        this.jdbc = jdbc;
        this.currentUser = currentUser;
    }

    @GetMapping("/{id}/messages")
    public ResponseEntity<Object> thread(@PathVariable UUID id, Principal principal) {
        UserRef caller = currentUser.require(principal);
        List<UUID> agents = jdbc.query("SELECT assigned_agent_id FROM conversations WHERE id = ?",
                (rs, i) -> rs.getObject("assigned_agent_id", UUID.class), id);
        if (agents.isEmpty()) {
            throw ApiException.notFound();
        }
        if (!caller.isManager() && !caller.id().equals(agents.get(0))) {
            throw ApiException.notFound(); // not visible to this rep, so not revealed either
        }
        List<Map<String, Object>> messages = jdbc.queryForList(
                // flow_media_id: the flow file a bot message carried (plan 24), read at /automation/flows/media/{id}
                "SELECT id, sender_type, sender_id, content_type, content_text, media_type, status, created_at, "
                        + "CASE WHEN media_url LIKE 'flow-media:%' THEN substr(media_url, 12) END AS flow_media_id "
                        + "FROM messages WHERE conversation_id = ? ORDER BY created_at, id", id);
        return ResponseEntity.ok(messages);
    }
}
