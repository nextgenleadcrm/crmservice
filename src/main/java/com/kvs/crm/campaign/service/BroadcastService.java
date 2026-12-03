package com.kvs.crm.campaign.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.campaign.service.AudienceQuery.Audience;
import com.kvs.crm.campaign.service.AudienceQuery.Count;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.channel.service.TemplateService.Template;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Broadcasts (docs/plans/17-broadcasts.md). Phase 1: drafts and the audience preview. Sending comes in Phase 2.
 * Managers and admins only. Everyone with access sees every broadcast; only its creator (or an admin) changes a draft.
 */
@Service
public class BroadcastService {

    /** Samples shown in step 3 */
    static final int SAMPLES = 3;

    /** What the wizard saves, and what the preview reads */
    public record BroadcastRequest(String name, UUID templateId, String phoneNumberId, Audience audience) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final AudienceQuery audiences;
    private final TemplateService templates;
    private final ObjectMapper json;
    private final Clock clock;

    public BroadcastService(JdbcTemplate jdbc, LeadAccess access, AudienceQuery audiences, TemplateService templates,
                            ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.audiences = audiences;
        this.templates = templates;
        this.json = json;
        this.clock = clock;
    }

    // ---- Preview ----

    /**
     * The count of who receives it and who is left out, and the message as 3 of them would read it. The template and
     * number are optional here: without a template the count assumes Marketing (capped) and there are no message texts.
     */
    public Map<String, Object> preview(UserRef caller, BroadcastRequest request) {
        access.requireManager(caller);
        Template template = request.templateId() == null ? null : sendableTemplate(request.templateId(), request.phoneNumberId());
        boolean marketing = template == null || "MARKETING".equals(template.category());
        Count count = audiences.count(caller, request.audience(), marketing);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", count.eligible());
        out.put("matched", count.matched());
        Map<String, Object> left = new LinkedHashMap<>();
        left.put("noPhone", count.noPhone());
        left.put("noConsent", count.noConsent());
        left.put("optedOut", count.optedOut());
        left.put("recentlySent", count.recentlySent());
        out.put("leftOut", left);
        out.put("marketing", marketing);
        // A name fallback ("there") for a quarter or more of the audience is worth a warning in step 3
        boolean usesName = template != null && template.variables().stream().anyMatch(v -> "CUSTOMER_FIRST_NAME".equals(v.source()));
        out.put("withoutName", usesName ? count.eligibleWithoutName() : 0);

        List<Map<String, Object>> samples = audiences.members(caller, request.audience(), marketing, SAMPLES).stream().map(m -> {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("contactId", m.contactId());
            s.put("name", m.name());
            s.put("phone", mask(m.phone()));
            if (template != null) {
                s.put("text", templates.fill(template, sources(m.contactId(), caller)).preview());
            }
            return s;
        }).toList();
        out.put("samples", samples);
        return out;
    }

    // ---- Drafts ----

    public List<Map<String, Object>> list(UserRef caller) {
        access.requireManager(caller);
        return jdbc.query(SELECT + " ORDER BY b.created_at DESC LIMIT 500", (rs, i) -> row(rs));
    }

    public Map<String, Object> get(UserRef caller, UUID id) {
        access.requireManager(caller);
        return find(id);
    }

    public Map<String, Object> create(UserRef caller, BroadcastRequest request) {
        access.requireManager(caller);
        validate(caller, request);
        Timestamp now = Timestamp.from(clock.instant());
        UUID id = jdbc.queryForObject(
                "INSERT INTO broadcast (tenant_id, name, template_id, phone_number_id, audience, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?) RETURNING id",
                UUID.class, tenant(), request.name().trim(), request.templateId(), request.phoneNumberId(),
                audienceJson(request.audience()), caller.id(), now, now);
        return find(id);
    }

    /** Changes a draft or a scheduled broadcast. Only its creator or an admin may. */
    public Map<String, Object> update(UserRef caller, UUID id, BroadcastRequest request) {
        access.requireManager(caller);
        Map<String, Object> current = find(id);
        requireOwner(caller, current);
        String status = (String) current.get("status");
        if (!"draft".equals(status) && !"scheduled".equals(status)) {
            throw ApiException.conflict("not_editable", "Only a draft or a scheduled broadcast can be changed");
        }
        validate(caller, request);
        jdbc.update("UPDATE broadcast SET name = ?, template_id = ?, phone_number_id = ?, audience = CAST(? AS jsonb), updated_at = ? "
                        + "WHERE id = ?", request.name().trim(), request.templateId(), request.phoneNumberId(),
                audienceJson(request.audience()), Timestamp.from(clock.instant()), id);
        return find(id);
    }

    /** Deletes a draft. A broadcast that went out stays, as the record of what was sent. */
    public void delete(UserRef caller, UUID id) {
        access.requireManager(caller);
        Map<String, Object> current = find(id);
        requireOwner(caller, current);
        if (!"draft".equals(current.get("status"))) {
            throw ApiException.conflict("not_deletable", "Only a draft can be deleted");
        }
        jdbc.update("DELETE FROM broadcast WHERE id = ?", id);
    }

    // ---- Helpers ----

    private void validate(UserRef caller, BroadcastRequest r) {
        if (r.name() == null || r.name().isBlank() || r.name().trim().length() > 120) {
            throw ApiException.badRequest("bad_name", "Give the broadcast a name of up to 120 characters");
        }
        if (r.templateId() == null) {
            throw ApiException.badRequest("template_required", "Choose a template");
        }
        sendableTemplate(r.templateId(), r.phoneNumberId());
        // Checks the filters, including that the branches are the sender's
        audiences.count(caller, r.audience(), true);
    }

    /** An approved, enabled, complete template of the sending number's WhatsApp account */
    private Template sendableTemplate(UUID templateId, String phoneNumberId) {
        if (phoneNumberId == null || phoneNumberId.isBlank()) {
            throw ApiException.badRequest("number_required", "Choose the number it goes from");
        }
        String waba = templates.wabaOf(phoneNumberId);
        if (waba == null) {
            throw ApiException.badRequest("bad_number", "That WhatsApp number is not saved in Settings");
        }
        return templates.sendable(templateId, waba).orElseThrow(() -> ApiException.badRequest("template_not_sendable",
                "That template is not approved and enabled for this number's WhatsApp account"));
    }

    private void requireOwner(UserRef caller, Map<String, Object> broadcast) {
        if (!caller.isAdmin() && !caller.id().equals(broadcast.get("createdBy"))) {
            throw ApiException.forbidden("not_your_broadcast", "Only the person who made this broadcast, or an admin, can change it");
        }
    }

    /** The values for each template source, for one contact: their first name, their latest lead's product and doctor */
    Map<String, String> sources(UUID contactId, UserRef caller) {
        Map<String, String> out = new HashMap<>();
        out.put("REP_FIRST_NAME", firstName(first(jdbc.queryForList("SELECT name FROM common.users WHERE id = ?", String.class, caller.id()))));
        out.put("CUSTOMER_FIRST_NAME", firstName(first(jdbc.queryForList("SELECT name FROM contacts WHERE id = ?", String.class, contactId))));
        out.put("PRODUCT", first(jdbc.queryForList(
                "SELECT COALESCE(s.label, d.product) FROM deals d LEFT JOIN skill s ON s.type = 'PRODUCT' AND s.code = d.product "
                        + "WHERE d.contact_id = ? AND d.product IS NOT NULL ORDER BY d.created_at DESC LIMIT 1", String.class, contactId)));
        out.put("DOCTOR", first(jdbc.queryForList(
                "SELECT doc.name FROM deals d JOIN doctor doc ON doc.id = d.doctor_id WHERE d.contact_id = ? "
                        + "ORDER BY d.created_at DESC LIMIT 1", String.class, contactId)));
        out.put("BUSINESS_NAME", first(jdbc.queryForList(
                "SELECT display_name FROM common.tenant_schemas WHERE tenant_id = ?", String.class, tenant())));
        return out;
    }

    private static final String SELECT = "SELECT b.id, b.name, b.template_id, t.name AS template_name, t.language AS template_language, "
            + "t.category, b.phone_number_id, wc.label AS number_label, b.audience::text AS audience, b.status, b.scheduled_at, "
            + "b.started_at, b.finished_at, b.paused_reason, b.total_recipients, b.created_by, u.name AS created_by_name, b.created_at, "
            + "b.updated_at, r.sent, r.delivered, r.read, r.replied, r.failed, r.pending "
            + "FROM broadcast b LEFT JOIN whatsapp_template t ON t.id = b.template_id "
            + "LEFT JOIN whatsapp_config wc ON wc.phone_number_id = b.phone_number_id "
            + "LEFT JOIN common.users u ON u.id = b.created_by "
            // Counted on read (plan 17): a recipient that reached a later step also counts for the earlier ones
            + "LEFT JOIN LATERAL (SELECT "
            + "count(*) FILTER (WHERE status IN ('sent','delivered','read','replied')) AS sent, "
            + "count(*) FILTER (WHERE status IN ('delivered','read','replied')) AS delivered, "
            + "count(*) FILTER (WHERE status IN ('read','replied')) AS read, "
            + "count(*) FILTER (WHERE status = 'replied') AS replied, "
            + "count(*) FILTER (WHERE status = 'failed') AS failed, "
            + "count(*) FILTER (WHERE status = 'pending') AS pending "
            + "FROM broadcast_recipient br WHERE br.broadcast_id = b.id) r ON true";

    private Map<String, Object> find(UUID id) {
        List<Map<String, Object>> rows = jdbc.query(SELECT + " WHERE b.id = ?", (rs, i) -> row(rs), id);
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        return rows.get(0);
    }

    private Map<String, Object> row(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getObject("id", UUID.class));
        m.put("name", rs.getString("name"));
        m.put("templateId", rs.getObject("template_id", UUID.class));
        m.put("templateName", rs.getString("template_name"));
        m.put("templateLanguage", rs.getString("template_language"));
        m.put("category", rs.getString("category"));
        m.put("phoneNumberId", rs.getString("phone_number_id"));
        m.put("numberLabel", rs.getString("number_label"));
        m.put("audience", readAudience(rs.getString("audience")));
        m.put("status", rs.getString("status"));
        m.put("scheduledAt", instant(rs, "scheduled_at"));
        m.put("startedAt", instant(rs, "started_at"));
        m.put("finishedAt", instant(rs, "finished_at"));
        m.put("pausedReason", rs.getString("paused_reason"));
        m.put("totalRecipients", rs.getInt("total_recipients"));
        m.put("createdBy", rs.getObject("created_by", UUID.class));
        m.put("createdByName", rs.getString("created_by_name"));
        m.put("createdAt", instant(rs, "created_at"));
        m.put("updatedAt", instant(rs, "updated_at"));
        Map<String, Object> counts = new LinkedHashMap<>();
        for (String k : List.of("sent", "delivered", "read", "replied", "failed", "pending")) {
            counts.put(k, rs.getInt(k));
        }
        m.put("counts", counts);
        return m;
    }

    private String audienceJson(Audience audience) {
        try {
            return json.writeValueAsString(audience == null ? Audience.any() : audience);
        } catch (Exception e) {
            throw new IllegalStateException("Could not store the audience");
        }
    }

    private Audience readAudience(String text) {
        try {
            return text == null ? Audience.any() : json.readValue(text, Audience.class);
        } catch (Exception e) {
            return Audience.any();
        }
    }

    /** "+919876543210" to "+91 98••• ••210": enough to recognise, not enough to copy */
    static String mask(String phone) {
        if (phone == null || phone.length() < 8) {
            return phone;
        }
        String digits = phone.startsWith("+") ? phone.substring(1) : phone;
        if (digits.length() < 7) {
            return phone;
        }
        String cc = digits.length() > 10 ? digits.substring(0, digits.length() - 10) : "";
        String local = digits.substring(cc.length());
        return (cc.isEmpty() ? "" : "+" + cc + " ") + local.substring(0, 2) + "••• ••" + local.substring(local.length() - 3);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }

    private static String firstName(String full) {
        return full == null || full.isBlank() ? null : full.trim().split("\\s+")[0];
    }

    private static String first(List<String> values) {
        return values.isEmpty() ? null : values.get(0);
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
