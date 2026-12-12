package com.kvs.crm.automation.service;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.MediaUploads;
import com.kvs.crm.channel.service.TemplateImages;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;

/**
 * The files of flow steps (docs/plans/24-flow-media-steps.md), in the tenant's flow_media: the picture of a send_image step or
 * above an Ask with buttons step, and the PDF of a send_document step. An admin uploads one from the editor; the step keeps
 * its id (image_id or document_id). The engine sends it through MediaUploads, so a file is uploaded to Meta once per number.
 */
@Service
public class FlowMedia {

    /** A file no step names is kept this long after its upload, so an editor can upload it before the flow is saved */
    static final Duration UNUSED_KEPT = Duration.ofDays(1);
    public static final int MAX_DOCUMENT_BYTES = 10 * 1024 * 1024;
    public static final String PDF = "application/pdf";
    /** How a sent message names its flow file in messages.media_url (inbound files are "meta-media:") */
    public static final String URL_PREFIX = "flow-media:";

    /** What an upload is for: a picture (JPG or PNG, 5 MB) or a document (PDF, 10 MB) */
    public enum Kind { IMAGE, DOCUMENT }

    public record Info(UUID id, String fileName, String contentType, int size) {
    }

    public record Item(UUID id, String contentType, String fileName, String sha256) {
        public boolean isImage() {
            return contentType.startsWith("image/");
        }
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final Clock clock;

    public FlowMedia(JdbcTemplate jdbc, LeadAccess access, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
    }

    /** Keeps a file for a step, checked by its first bytes, not its name. Admins only. */
    public Info upload(UserRef caller, Kind kind, String fileName, byte[] bytes) {
        access.requireAdmin(caller);
        boolean document = kind == Kind.DOCUMENT;
        if (bytes == null || bytes.length == 0) {
            throw document ? ApiException.badRequest("no_document", "Choose a PDF") : ApiException.badRequest("no_image", "Choose a picture");
        }
        if (document) {
            if (bytes.length > MAX_DOCUMENT_BYTES) {
                throw ApiException.badRequest("document_too_big", "The PDF is at most 10 MB");
            }
            if (!isPdf(bytes)) {
                throw ApiException.badRequest("bad_document", "The document is a PDF");
            }
        } else {
            if (bytes.length > TemplateImages.MAX_BYTES) {
                throw ApiException.badRequest("image_too_big", "The picture is at most 5 MB");
            }
            if (TemplateImages.sniff(bytes) == null) {
                throw ApiException.badRequest("bad_image", "The picture is a JPG or PNG");
            }
        }
        String type = document ? PDF : TemplateImages.sniff(bytes);
        String name = TemplateImages.cleanName(fileName, type);
        UUID id = jdbc.queryForObject("INSERT INTO flow_media (content_type, file_name, bytes, sha256, uploaded_by, uploaded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?) RETURNING id", UUID.class,
                type, name, bytes, TemplateImages.sha256(bytes), caller.id(), Timestamp.from(clock.instant()));
        return new Info(id, name, type, bytes.length);
    }

    static boolean isPdf(byte[] b) {
        return b.length >= 5 && Arrays.equals(Arrays.copyOf(b, 5), "%PDF-".getBytes(StandardCharsets.US_ASCII));
    }

    /** The file's bytes, for the editor's preview. Every role can read flows, so every role can read this. */
    public Optional<byte[]> bytes(UUID id) {
        return jdbc.query("SELECT bytes FROM flow_media WHERE id = ?", (rs, i) -> rs.getBytes(1), id).stream().findFirst();
    }

    public Optional<Item> get(UUID id) {
        return jdbc.query("SELECT id, content_type, file_name, sha256 FROM flow_media WHERE id = ?",
                (rs, i) -> new Item(rs.getObject("id", UUID.class), rs.getString("content_type"), rs.getString("file_name"),
                        rs.getString("sha256")), id).stream().findFirst();
    }

    /** The file as a MediaUploads.Media when it is of this kind, whose bytes are read only if Meta needs a new upload */
    public Optional<MediaUploads.Media> media(UUID id, Kind kind) {
        return get(id).filter(i -> i.isImage() == (kind == Kind.IMAGE))
                .map(i -> new MediaUploads.Media(i.sha256(), i.fileName(), i.contentType(),
                        () -> bytes(id).orElseThrow(() -> new IllegalStateException("flow media " + id + " is gone"))));
    }

    /** Removes the files no step names and no sent message shows, a day after their upload. Returns how many. */
    public int cleanUp() {
        return jdbc.update("DELETE FROM flow_media m WHERE m.uploaded_at < ? AND NOT EXISTS (SELECT 1 FROM flow_node n "
                + "WHERE n.config->>'image_id' = m.id::text OR n.config->>'document_id' = m.id::text) "
                + "AND NOT EXISTS (SELECT 1 FROM messages s WHERE s.media_url = '" + URL_PREFIX + "' || m.id::text)",
                Timestamp.from(clock.instant().minus(UNUSED_KEPT)));
    }
}
