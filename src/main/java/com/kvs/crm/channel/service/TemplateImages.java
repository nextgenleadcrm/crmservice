package com.kvs.crm.channel.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The picture of a template's image header (docs/plans/14-whatsapp-templates.md, image header). It is kept in the tenant's
 * whatsapp_template_image. Meta needs it twice: a sample for its review at submit (the app's resumable upload), and a media id
 * on every send, uploaded to the sending number once and reused while Meta keeps it.
 */
@Service
public class TemplateImages {

    /** Meta's limit for a header picture */
    public static final int MAX_BYTES = 5 * 1024 * 1024;
    /** Meta's limit for a header video (MP4, plan 28) */
    public static final int MAX_VIDEO_BYTES = 16 * 1024 * 1024;

    public record Image(String contentType, String fileName, byte[] bytes, String sha256) {
    }

    /** The media id Meta gives a sent header, and its kind for the send: "image" or "video" */
    public record HeaderMedia(String mediaId, String kind) {
    }

    private final JdbcTemplate jdbc;
    private final MetaGraph graph;
    private final ChannelSettings settings;
    private final Clock clock;
    private final MediaUploads uploads;
    private final MetaPlatformApp platform;

    public TemplateImages(JdbcTemplate jdbc, MetaGraph graph, ChannelSettings settings, Clock clock, MediaUploads uploads,
                          MetaPlatformApp platform) {
        this.jdbc = jdbc;
        this.graph = graph;
        this.settings = settings;
        this.clock = clock;
        this.uploads = uploads;
        this.platform = platform;
    }

    /** JPG or PNG by the file's first bytes (not its name), or null */
    public static String sniff(byte[] b) {
        if (b == null || b.length < 8) {
            return null;
        }
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
            return "image/png";
        }
        return null;
    }

    /** A template's header file: a JPG or PNG picture, or an MP4 video (plan 28), by its first bytes, or null. Flows use {@link #sniff}. */
    public static String sniffMedia(byte[] b) {
        String image = sniff(b);
        if (image != null) {
            return image;
        }
        // An MP4 has "ftyp" at byte 4
        if (b != null && b.length >= 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
            return "video/mp4";
        }
        return null;
    }

    /** Keeps the file for a template, replacing the one before. Checks the type (a picture for an IMAGE header, an MP4 for a VIDEO header) and size. */
    void save(UUID templateId, String headerFormat, String fileName, byte[] bytes, UUID by) {
        if (bytes == null || bytes.length == 0) {
            throw ApiException.badRequest("no_image", "Choose a picture");
        }
        if (bytes.length > MAX_VIDEO_BYTES) {
            throw ApiException.badRequest("image_too_big", "A picture is at most 5 MB, a video at most 16 MB");
        }
        String type = sniffMedia(bytes);
        if (type == null) {
            throw ApiException.badRequest("bad_image", "The file is a JPG or PNG picture, or an MP4 video");
        }
        boolean video = "video/mp4".equals(type);
        if (TemplateService.VIDEO.equals(headerFormat) != video) {
            throw ApiException.badRequest("bad_image", video ? "This template has a picture header: choose a JPG or PNG"
                    : "This template has a video header: choose an MP4 video");
        }
        if (!video && bytes.length > MAX_BYTES) {
            throw ApiException.badRequest("image_too_big", "A picture is at most 5 MB");
        }
        String name = cleanName(fileName, type);
        jdbc.update("INSERT INTO whatsapp_template_image (template_id, content_type, file_name, bytes, sha256, uploaded_by, uploaded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (template_id) DO UPDATE SET content_type = EXCLUDED.content_type, "
                        + "file_name = EXCLUDED.file_name, bytes = EXCLUDED.bytes, sha256 = EXCLUDED.sha256, uploaded_by = EXCLUDED.uploaded_by, "
                        + "uploaded_at = EXCLUDED.uploaded_at",
                templateId, type, name, bytes, sha256(bytes), by, Timestamp.from(clock.instant()));
    }

    void remove(UUID templateId) {
        jdbc.update("DELETE FROM whatsapp_template_image WHERE template_id = ?", templateId);
    }

    public Optional<Image> get(UUID templateId) {
        return jdbc.query("SELECT content_type, file_name, bytes, sha256 FROM whatsapp_template_image WHERE template_id = ?",
                (rs, i) -> new Image(rs.getString("content_type"), rs.getString("file_name"), rs.getBytes("bytes"), rs.getString("sha256")),
                templateId).stream().findFirst();
    }

    /**
     * Meta's handle for the review sample. The app is the one the sending number belongs to: the platform app for a number
     * connected with Connect with Meta (its id comes from the environment), else the tenant's own App ID from Settings → WhatsApp.
     */
    String reviewHandle(String token, String phoneNumberId, Image image) {
        String appId = reviewAppId(phoneNumberId);
        if (appId == null || appId.isBlank()) {
            throw ApiException.badRequest("no_app_id", platformNumber(phoneNumberId)
                    ? "The platform's Meta app id is not set on the server: Meta needs it to take the picture for review"
                    : "Save the App ID in Settings → WhatsApp first: Meta needs it to take the picture for review");
        }
        return graph.uploadSample("template_image", token, appId, image.fileName(), image.contentType(), image.bytes());
    }

    private String reviewAppId(String phoneNumberId) {
        return platformNumber(phoneNumberId) ? platform.appId() : settings.appState().appId();
    }

    private boolean platformNumber(String phoneNumberId) {
        return jdbc.queryForList("SELECT meta_app FROM common.channel_number WHERE provider = 'WHATSAPP' AND external_id = ?",
                        String.class, phoneNumberId).stream().anyMatch(MetaAppKind.PLATFORM::equals);
    }

    /**
     * The media id for the header of this template when sent from this number, or null when the template has no image
     * header (or there is no tenant, as for a message sent before the tenant is known). Throws when the template needs a
     * picture that was never uploaded here.
     */
    public String headerMediaId(String phoneNumberId, String name, String language) {
        HeaderMedia media = headerMedia(phoneNumberId, name, language);
        return media == null ? null : media.mediaId();
    }

    /** The media id of the template's header and its kind ("image" or "video"), or null when it has no picture or video header */
    public HeaderMedia headerMedia(String phoneNumberId, String name, String language) {
        if (TenantContext.current().isEmpty()) {
            return null;
        }
        List<java.util.Map<String, Object>> rows = jdbc.queryForList(
                "SELECT t.id, t.header_format, i.sha256 FROM whatsapp_template t JOIN whatsapp_config c ON c.waba_id = t.waba_id "
                        + "LEFT JOIN whatsapp_template_image i ON i.template_id = t.id "
                        + "WHERE c.phone_number_id = ? AND t.name = ? AND t.language = ? AND t.header_format IN ('IMAGE', 'VIDEO') LIMIT 1",
                phoneNumberId, name, language);
        if (rows.isEmpty()) {
            return null;
        }
        String sha = (String) rows.get(0).get("sha256");
        if (sha == null) {
            throw ApiException.conflict("image_missing",
                    "The template " + name + " has a picture header. Add its picture in Settings → WhatsApp → Templates.");
        }
        UUID templateId = (UUID) rows.get(0).get("id");
        Image image = get(templateId).orElseThrow();
        String id = uploads.mediaId("template_image", phoneNumberId,
                new MediaUploads.Media(sha, image.fileName(), image.contentType(), image::bytes));
        return new HeaderMedia(id, "VIDEO".equals(rows.get(0).get("header_format")) ? "video" : "image");
    }

    /** The file name as Meta will see it: no path, safe characters, the right extension, at most 100 characters */
    public static String cleanName(String fileName, String type) {
        String base = fileName == null ? "" : fileName.replaceAll(".*[/\\\\]", "").replaceAll("\\.[A-Za-z0-9]+$", "");
        base = base.replaceAll("[^A-Za-z0-9_-]+", "-").replaceAll("^-+|-+$", "");
        if (base.isBlank()) {
            base = "header";
        }
        if (base.length() > 90) {
            base = base.substring(0, 90);
        }
        return base + ("image/png".equals(type) ? ".png" : "application/pdf".equals(type) ? ".pdf"
                : "video/mp4".equals(type) ? ".mp4" : ".jpg");
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
