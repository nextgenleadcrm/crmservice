package com.kvs.crm.channel.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;

/**
 * Meta's media id for a picture on one sending number (template headers, plan 14; flow pictures, plan 24). A picture is
 * known by its sha256, so the same picture is uploaded once per number and reused while Meta keeps it.
 */
@Service
public class MediaUploads {

    /** Meta keeps uploaded media for 30 days; an id older than this is uploaded again */
    static final Duration MEDIA_REUSE = Duration.ofDays(25);

    /** A picture to send: its bytes are read only when it has to be uploaded */
    public record Media(String sha256, String fileName, String contentType, Supplier<byte[]> bytes) {
    }

    private final JdbcTemplate jdbc;
    private final MetaGraph graph;
    private final ChannelSettings settings;
    private final Clock clock;

    public MediaUploads(JdbcTemplate jdbc, MetaGraph graph, ChannelSettings settings, Clock clock) {
        this.jdbc = jdbc;
        this.graph = graph;
        this.settings = settings;
        this.clock = clock;
    }

    /** The media id of this picture on this number: the one kept from an upload in the last 25 days, else a new upload */
    public String mediaId(String step, String phoneNumberId, Media media) {
        Instant now = clock.instant();
        List<String> cached = jdbc.queryForList("SELECT media_id FROM whatsapp_media_upload WHERE phone_number_id = ? AND sha256 = ? "
                + "AND uploaded_at > ?", String.class, phoneNumberId, media.sha256(), Timestamp.from(now.minus(MEDIA_REUSE)));
        if (!cached.isEmpty()) {
            return cached.get(0);
        }
        String mediaId = graph.uploadMedia(step, settings.accessToken(phoneNumberId), phoneNumberId, media.fileName(),
                media.contentType(), media.bytes().get());
        jdbc.update("INSERT INTO whatsapp_media_upload (phone_number_id, sha256, media_id, uploaded_at) VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT (phone_number_id, sha256) DO UPDATE SET media_id = EXCLUDED.media_id, uploaded_at = EXCLUDED.uploaded_at",
                phoneNumberId, media.sha256(), mediaId, Timestamp.from(now));
        return mediaId;
    }
}
