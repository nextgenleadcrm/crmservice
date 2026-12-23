package com.kvs.crm.channel.service;

import com.kvs.core.messaging.JobQueue;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.channel.job.InboundMediaJob;
import com.kvs.crm.notification.service.LiveEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The files customers send on WhatsApp (docs/plans/31-inbound-media.md), in the tenant's message_media: photos, stickers, voice
 * notes, videos and documents. A webhook carries only Meta's media id, and Meta deletes the file after 7 days, so a job fetches
 * each file as it arrives. The hourly sweep queues again what failed, and the files that came in before this was built.
 */
@Slf4j
@Service
public class InboundMedia {

    /** How a customer's message names its file in messages.media_url (a flow's files are "flow-media:") */
    public static final String URL_PREFIX = "meta-media:";
    /** Meta keeps a received file this long */
    static final Duration KEPT_BY_META = Duration.ofDays(7);
    /** A file still waiting after this long is queued again by the sweep */
    static final Duration RETRY_AFTER = Duration.ofMinutes(55);
    /** Photos, audio and video are at most 16 MB at Meta; a document can be 100 MB, and one over this limit is not kept */
    public static final int MAX_BYTES = 20 * 1024 * 1024;

    /** Types the browser may show as they are. Anything else (HTML, SVG, an unknown type) is only ever a download. */
    private static final Set<String> INLINE = Set.of("image/jpeg", "image/png", "image/webp", "application/pdf",
            "audio/aac", "audio/amr", "audio/mpeg", "audio/mp4", "audio/ogg", "video/mp4", "video/3gpp");

    /** A file ready to be sent to the browser */
    public record File(String name, String contentType, boolean inline, byte[] bytes) {
    }

    private record Row(String state, String mediaId, String phoneNumberId, Instant receivedAt) {
    }

    private final JdbcTemplate jdbc;
    private final JobQueue jobs;
    private final MetaGraph graph;
    private final ChannelSettings settings;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    public InboundMedia(JdbcTemplate jdbc, JobQueue jobs, MetaGraph graph, ChannelSettings settings,
                        ApplicationEventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.graph = graph;
        this.settings = settings;
        this.events = events;
        this.clock = clock;
    }

    /** A message older than this has no file at Meta any more */
    public Instant oldestKept() {
        return clock.instant().minus(KEPT_BY_META);
    }

    /** Notes that a message has a file and queues its download, in the caller's transaction. A second call changes nothing. */
    @Transactional
    public void queue(UUID messageId, String fileName) {
        int added = jdbc.update("INSERT INTO message_media (message_id, file_name, requested_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                messageId, cleanName(fileName), Timestamp.from(clock.instant()));
        if (added > 0) {
            jobs.enqueue(InboundMediaJob.TYPE, Map.of("messageId", messageId.toString()));
        }
    }

    /**
     * Fetches one file. Does nothing when it is already kept or given up. No transaction is held while Meta answers.
     * Throws MetaCallException when Meta refuses or can't be reached: the job decides whether to try again.
     */
    public void fetch(UUID messageId) {
        Optional<Row> found = jdbc.query("SELECT f.state, m.media_url, m.phone_number_id, m.created_at FROM message_media f "
                        + "JOIN messages m ON m.id = f.message_id WHERE f.message_id = ? AND m.media_url LIKE 'meta-media:%'",
                (rs, i) -> new Row(rs.getString("state"), rs.getString("media_url").substring(URL_PREFIX.length()),
                        rs.getString("phone_number_id"), rs.getTimestamp("created_at").toInstant()), messageId).stream().findFirst();
        if (found.isEmpty() || !Set.of("PENDING", "FAILED").contains(found.get().state())) {
            return;
        }
        Row row = found.get();
        if (row.receivedAt().isBefore(oldestKept())) {
            finish(messageId, "EXPIRED", null);
            return;
        }
        String token = settings.accessToken(row.phoneNumberId());
        if (token.isBlank()) {
            throw new MetaCallException(new MetaError("media", null, null, null, "The number has no access token saved."));
        }
        MetaGraph.MediaInfo info = graph.mediaInfo("media", token, row.mediaId());
        byte[] bytes = info.size() > MAX_BYTES ? null : graph.downloadMedia("media_download", token, info.url(), MAX_BYTES);
        if (bytes == null) {
            jdbc.update("UPDATE message_media SET size_bytes = ? WHERE message_id = ?", info.size() > 0 ? info.size() : null, messageId);
            finish(messageId, "TOO_BIG", null);
            return;
        }
        if (bytes.length == 0) {
            throw new MetaCallException(new MetaError("media_download", null, null, null, "Meta returned an empty file."));
        }
        jdbc.update("UPDATE message_media SET state = 'READY', content_type = ?, size_bytes = ?, bytes = ?, last_error = NULL, fetched_at = ? "
                + "WHERE message_id = ?", baseType(info.mimeType()), bytes.length, bytes, Timestamp.from(clock.instant()), messageId);
        announce(messageId);
    }

    /** The job gave up for now. The sweep tries again until Meta no longer has the file. */
    public void failed(UUID messageId, String reason) {
        finish(messageId, "FAILED", reason);
    }

    private void finish(UUID messageId, String state, String reason) {
        jdbc.update("UPDATE message_media SET state = ?, last_error = ? WHERE message_id = ? AND state <> 'READY'", state, reason, messageId);
        announce(messageId);
    }

    /** Tells the people who can see the conversation that the file can be shown (or not) */
    private void announce(UUID messageId) {
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        jdbc.query("SELECT c.id, c.assigned_agent_id FROM messages m JOIN conversations c ON c.id = m.conversation_id WHERE m.id = ?", rs -> {
            events.publishEvent(LiveEvent.toOwnerAndManagers(tenant, rs.getObject("assigned_agent_id", UUID.class), "message.media",
                    Map.of("conversationId", rs.getObject("id", UUID.class))));
        }, messageId);
    }

    /**
     * One pass for the current tenant: gives up on files Meta no longer has, queues the files of recent messages that have no row
     * (they came in before plan 31), and queues again what failed or got stuck. Returns how many downloads it queued.
     */
    @Transactional
    public int sweep() {
        Timestamp now = Timestamp.from(clock.instant());
        Timestamp oldest = Timestamp.from(oldestKept());
        jdbc.update("UPDATE message_media f SET state = 'EXPIRED' FROM messages m WHERE m.id = f.message_id "
                + "AND f.state IN ('PENDING','FAILED') AND m.created_at < ?", oldest);
        List<UUID> due = new java.util.ArrayList<>(jdbc.queryForList(
                "INSERT INTO message_media (message_id, requested_at) SELECT m.id, ? FROM messages m "
                        + "WHERE m.sender_type = 'customer' AND m.media_url LIKE 'meta-media:%' AND m.media_url <> 'meta-media:null' "
                        + "AND m.created_at >= ? AND NOT EXISTS (SELECT 1 FROM message_media f WHERE f.message_id = m.id) "
                        + "ON CONFLICT DO NOTHING RETURNING message_id", UUID.class, now, oldest));
        due.addAll(jdbc.queryForList("UPDATE message_media SET requested_at = ? WHERE state IN ('PENDING','FAILED') AND requested_at < ? "
                + "RETURNING message_id", UUID.class, now, Timestamp.from(clock.instant().minus(RETRY_AFTER))));
        due.forEach(id -> jobs.enqueue(InboundMediaJob.TYPE, Map.of("messageId", id.toString())));
        if (!due.isEmpty()) {
            log.info("Queued {} WhatsApp files to fetch", due.size());
        }
        return due.size();
    }

    /** A kept file of a message in this conversation. The caller has checked who may read the conversation. */
    public Optional<File> file(UUID conversationId, UUID messageId) {
        return jdbc.query("SELECT f.file_name, f.content_type, f.bytes FROM message_media f JOIN messages m ON m.id = f.message_id "
                + "WHERE f.message_id = ? AND m.conversation_id = ? AND f.state = 'READY'", (rs, i) -> {
            String type = rs.getString("content_type");
            boolean inline = type != null && INLINE.contains(type);
            String name = rs.getString("file_name");
            return new File(name != null ? name : "whatsapp-file" + extension(type), inline ? type : "application/octet-stream",
                    inline, rs.getBytes("bytes"));
        }, messageId, conversationId).stream().findFirst();
    }

    /** "audio/ogg; codecs=opus" is audio/ogg */
    static String baseType(String mime) {
        return mime == null || mime.isBlank() ? "application/octet-stream" : mime.split(";")[0].trim().toLowerCase(Locale.ROOT);
    }

    /** The customer's file name without folders or control characters, at most 200 characters; null when nothing is left */
    static String cleanName(String name) {
        if (name == null) {
            return null;
        }
        String clean = name.replaceAll(".*[/\\\\]", "").replaceAll("\\p{Cntrl}", "").trim();
        if (clean.length() > 200) {
            // Keep the end, which has the extension
            clean = clean.substring(clean.length() - 200);
        }
        return clean.isEmpty() ? null : clean;
    }

    private static String extension(String type) {
        return switch (type == null ? "" : type) {
            case "image/jpeg" -> ".jpg";
            case "image/png" -> ".png";
            case "image/webp" -> ".webp";
            case "application/pdf" -> ".pdf";
            case "audio/ogg" -> ".ogg";
            case "audio/mpeg" -> ".mp3";
            case "audio/mp4" -> ".m4a";
            case "audio/aac" -> ".aac";
            case "audio/amr" -> ".amr";
            case "video/mp4" -> ".mp4";
            case "video/3gpp" -> ".3gp";
            case "text/plain" -> ".txt";
            case "application/msword" -> ".doc";
            case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> ".docx";
            case "application/vnd.ms-excel" -> ".xls";
            case "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> ".xlsx";
            default -> "";
        };
    }
}
