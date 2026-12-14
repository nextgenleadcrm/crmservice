package com.kvs.crm.campaign.service;

import com.kvs.crm.auth.service.BranchService;
import com.kvs.crm.channel.service.TemplateVariableService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.campaign.service.AudienceQuery.Audience;
import com.kvs.crm.campaign.service.AudienceQuery.Count;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.channel.service.TemplateService.Template;
import com.kvs.core.messaging.JobQueue;
import com.kvs.crm.campaign.job.BroadcastSendJob;
import com.kvs.crm.campaign.service.AudienceQuery.Member;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.web.ApiException;
import com.kvs.crm.notification.service.LiveEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Broadcasts (docs/plans/17-broadcasts.md): drafts, the audience preview, and sending (Phase 2). Managers and admins
 * only. Everyone with access sees every broadcast; only its creator (or an admin) changes, sends, cancels or retries it.
 *
 * <p>Sending: {@link #send} resolves the audience once, writes one {@code broadcast_recipient} row per contact with its
 * template values frozen, sets the broadcast to {@code sending} and queues the first {@link BroadcastSendJob}, all in one
 * transaction. Each job sends one batch and queues the next; the last one (or {@link BroadcastTick}) marks it sent.
 */
@Service
public class BroadcastService {

    /** Samples shown in step 3 */
    static final int SAMPLES = 3;

    /**
     * What the wizard saves, and what the preview reads. {@code uploadId} names an uploaded list (plan 26) that replaces the
     * filters: the audience is then the list's rows, and {@code audience} is ignored.
     */
    public record BroadcastRequest(String name, UUID templateId, String phoneNumberId, Audience audience, UUID uploadId,
                                   Map<String, Integer> fileVariables) {
        public BroadcastRequest(String name, UUID templateId, String phoneNumberId, Audience audience, UUID uploadId) {
            this(name, templateId, phoneNumberId, audience, uploadId, null);
        }

        public BroadcastRequest(String name, UUID templateId, String phoneNumberId, Audience audience) {
            this(name, templateId, phoneNumberId, audience, null, null);
        }
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final AudienceQuery audiences;
    private final TemplateService templates;
    private final ObjectMapper json;
    private final Clock clock;
    private final JobQueue jobs;
    private final BusinessHours hours;
    private final MessagingTier tiers;
    private final int maxRecipients;
    private final ApplicationEventPublisher events;
    private final BroadcastUploadService uploads;

    public BroadcastService(JdbcTemplate jdbc, LeadAccess access, AudienceQuery audiences, TemplateService templates,
                            ObjectMapper json, Clock clock, JobQueue jobs, BusinessHours hours, MessagingTier tiers,
                            ApplicationEventPublisher events, BroadcastUploadService uploads,
                            @Value("${crm.broadcast.max-recipients:250}") int maxRecipients) {
        this.uploads = uploads;
        this.tiers = tiers;
        this.events = events;
        this.jdbc = jdbc;
        this.access = access;
        this.audiences = audiences;
        this.templates = templates;
        this.json = json;
        this.clock = clock;
        this.jobs = jobs;
        this.hours = hours;
        this.maxRecipients = maxRecipients;
    }

    // ---- Preview ----

    /**
     * The count of who receives it and who is left out, and the message as 3 of them would read it. The template and
     * number are optional here: without a template the count assumes Marketing (capped) and there are no message texts.
     */
    public Map<String, Object> preview(UserRef caller, BroadcastRequest request) {
        access.requireAdmin(caller);
        Template template = request.templateId() == null ? null : sendableTemplate(request.templateId(), request.phoneNumberId());
        boolean marketing = template == null || "MARKETING".equals(template.category());
        if (request.uploadId() != null) {
            return uploadPreview(caller, request, template, marketing);
        }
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
        // Meta's limit of the number and what is left of it, or null when Meta can't say (the size limit still applies)
        out.put("tier", tierRoom(request.phoneNumberId(), clock.instant()).map(BroadcastService::tierView).orElse(null));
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

    /** The uploaded list's preview: the rows that get it, what is left out and why, and three of them as they would read */
    private Map<String, Object> uploadPreview(UserRef caller, BroadcastRequest request, Template template, boolean marketing) {
        UUID uploadId = request.uploadId();
        Map<String, Object> counts = uploads.counts(uploadId, marketing);
        BroadcastUploadService.SendPlan plan = uploads.plan(uploadId, marketing);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", plan.rows().size());
        out.put("matched", counts.get("total"));
        Map<String, Object> left = new LinkedHashMap<>();
        left.put("invalid", counts.get("invalid"));
        left.put("duplicate", counts.get("duplicate"));
        left.put("noConsent", counts.get("needsConsent"));
        left.put("optedOut", counts.get("optedOut"));
        left.put("recentlySent", counts.get("recentlySent"));
        out.put("leftOut", left);
        out.put("newNumbers", counts.get("newNumbers"));
        out.put("marketing", marketing);
        out.put("tier", tierRoom(request.phoneNumberId(), clock.instant()).map(BroadcastService::tierView).orElse(null));
        out.put("withoutName", 0);
        if (template != null) {
            checkFileVariables(request.fileVariables(), template, uploads.columnCount(uploadId));
        }
        out.put("fileVariables", fileVariableView(request.fileVariables(), plan.rows(), uploads.columnNames(uploadId)));
        List<Map<String, Object>> samples = plan.rows().stream().limit(SAMPLES).map(r -> {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("contactId", r.contactId());
            s.put("name", r.name());
            s.put("phone", mask(r.phone()));
            if (template != null) {
                s.put("text", templates.fill(template, sources(r.contactId(), r.name(), caller),
                        fileValues(request.fileVariables(), r.cells())).preview());
            }
            return s;
        }).toList();
        out.put("samples", samples);
        return out;
    }

    /** Per variable that comes from a file: its column's name and how many of the rows that get it have a blank cell there */
    private static List<Map<String, Object>> fileVariableView(Map<String, Integer> mapping, List<BroadcastUploadService.SendRow> rows,
                                                              List<String> columnNames) {
        if (mapping == null) {
            return List.of();
        }
        return mapping.entrySet().stream().sorted(Comparator.comparingInt(e -> Integer.parseInt(e.getKey()))).map(e -> {
            int column = e.getValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("variable", Integer.parseInt(e.getKey()));
            m.put("column", columnNames.get(column));
            m.put("blank", rows.stream().filter(r -> column >= r.cells().size() || Objects.toString(r.cells().get(column), "").isBlank())
                    .count());
            return m;
        }).toList();
    }

    // ---- Wizard options ----

    /**
     * What the wizard offers: the numbers, the approved and enabled templates of each number's WhatsApp account, and the
     * audience filters (the caller's branches, products, lead stages, languages), plus the size limit. Managers and admins.
     */
    public Map<String, Object> options(UserRef caller) {
        access.requireAdmin(caller);
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> numbers = jdbc.query("SELECT phone_number_id, label, display_phone, waba_id, is_default "
                + "FROM whatsapp_config ORDER BY is_default DESC, label NULLS LAST, phone_number_id", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("phoneNumberId", rs.getString("phone_number_id"));
            m.put("label", rs.getString("label"));
            m.put("displayPhone", rs.getString("display_phone"));
            m.put("wabaId", rs.getString("waba_id"));
            m.put("isDefault", rs.getBoolean("is_default"));
            return m;
        });
        out.put("numbers", numbers);
        Map<String, List<Map<String, Object>>> byWaba = new LinkedHashMap<>();
        for (Map<String, Object> n : numbers) {
            byWaba.computeIfAbsent((String) n.get("wabaId"), waba -> templates.approvedFor(waba).stream().map(t -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", t.id());
                m.put("name", t.name());
                m.put("language", t.language());
                m.put("category", t.category());
                m.put("headerText", t.headerText());
                // The header format and whether a picture is stored: the wizard shows the picture in its phone preview
                m.put("headerFormat", t.headerFormat());
                m.put("hasImage", t.hasImage());
                m.put("body", t.body());
                m.put("footerText", t.footerText());
                m.put("buttons", t.buttons());
                m.put("urlButton", t.urlButton());
                m.put("phoneButton", t.phoneButton());
                m.put("sources", t.variables().stream().map(TemplateService.Variable::source).toList());
                // The variable numbers, so the wizard can name each one that a file column may fill (plan 26, phase 5)
                m.put("variables", t.variables().stream()
                        .map(v -> Map.of("index", v.index(), "source", v.source())).toList());
                return m;
            }).toList());
        }
        out.put("templatesByWaba", byWaba);
        List<UUID> mine = audiences.branchesOf(caller);
        out.put("branches", jdbc.query("SELECT id, name FROM branch WHERE id = ANY(CAST(? AS uuid[])) ORDER BY name", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getObject("id", UUID.class));
            m.put("name", rs.getString("name"));
            return m;
        }, AudienceQuery.uuidArray(mine)));
        out.put("products", jdbc.query("SELECT code, label FROM skill WHERE type = 'PRODUCT' ORDER BY label", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", rs.getString("code"));
            m.put("label", rs.getString("label"));
            return m;
        }));
        out.put("stages", jdbc.query("SELECT s.code, s.name FROM pipeline_stages s JOIN pipelines p ON p.id = s.pipeline_id "
                + "WHERE p.code = 'LEADS' AND s.code IN ('NEW', 'CONTACTED', 'QUALIFIED', 'FOLLOW_UP') ORDER BY s.position", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", rs.getString("code"));
            m.put("name", rs.getString("name"));
            return m;
        }));
        out.put("languages", List.of("en", "hi"));
        out.put("maxRecipients", maxRecipients);
        return out;
    }

    // ---- Drafts ----

    // Reads are open to every signed-in role (reps read only); the writes below are admin only
    public List<Map<String, Object>> list(UserRef caller) {
        return jdbc.query(SELECT + " ORDER BY b.created_at DESC LIMIT 500", (rs, i) -> row(rs));
    }

    public Map<String, Object> get(UserRef caller, UUID id) {
        return find(id);
    }

    @Transactional
    public Map<String, Object> create(UserRef caller, BroadcastRequest request) {
        access.requireAdmin(caller);
        validate(caller, request);
        Timestamp now = Timestamp.from(clock.instant());
        UUID id = jdbc.queryForObject(
                "INSERT INTO broadcast (tenant_id, name, template_id, phone_number_id, audience, audience_kind, file_variables, "
                        + "created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?, CAST(? AS jsonb), ?, ?, ?) RETURNING id",
                UUID.class, tenant(), request.name().trim(), request.templateId(), request.phoneNumberId(),
                audienceJson(request.audience()), audienceKind(request), fileVariablesJson(request.fileVariables()),
                caller.id(), now, now);
        if (request.uploadId() != null) {
            uploads.attach(request.uploadId(), id);
        }
        return find(id);
    }

    private static String audienceKind(BroadcastRequest request) {
        return request.uploadId() == null ? "filters" : "upload";
    }

    /** Changes a draft or a scheduled broadcast. Only its creator or an admin may. */
    @Transactional
    public Map<String, Object> update(UserRef caller, UUID id, BroadcastRequest request) {
        access.requireAdmin(caller);
        Map<String, Object> current = find(id);
        requireOwner(caller, current);
        String status = (String) current.get("status");
        if (!"draft".equals(status) && !"scheduled".equals(status)) {
            throw ApiException.conflict("not_editable", "Only a draft or a scheduled broadcast can be changed");
        }
        if (recipientCount(id) > 0) {
            // It started sending and is waiting for the next business hours: its recipients and values are fixed
            throw ApiException.conflict("not_editable", "This broadcast has started sending and continues at the next opening. Cancel it to stop it.");
        }
        validate(caller, request);
        jdbc.update("UPDATE broadcast SET name = ?, template_id = ?, phone_number_id = ?, audience = CAST(? AS jsonb), "
                        + "audience_kind = ?, file_variables = CAST(? AS jsonb), updated_at = ? WHERE id = ?", request.name().trim(),
                request.templateId(), request.phoneNumberId(), audienceJson(request.audience()), audienceKind(request),
                fileVariablesJson(request.fileVariables()), Timestamp.from(clock.instant()), id);
        uploads.detach(id);
        if (request.uploadId() != null) {
            uploads.attach(request.uploadId(), id);
        }
        return find(id);
    }

    /** Deletes a draft. A broadcast that went out stays, as the record of what was sent. */
    public void delete(UserRef caller, UUID id) {
        access.requireAdmin(caller);
        Map<String, Object> current = find(id);
        requireOwner(caller, current);
        if (!"draft".equals(current.get("status"))) {
            throw ApiException.conflict("not_deletable", "Only a draft can be deleted");
        }
        jdbc.update("DELETE FROM broadcast WHERE id = ?", id);
    }

    // ---- Sending (Phase 2) ----

    /** Recipients a sent row waits before an unconfirmed send is given up as failed (a send never takes this long) */
    static final java.time.Duration UNCONFIRMED_AFTER = java.time.Duration.ofMinutes(10);

    /** What one broadcast row holds that sending needs, read under a row lock */
    record State(UUID id, String status, UUID createdBy, UUID templateId, String phoneNumberId, String audience, UUID uploadId,
                         Map<String, Integer> fileVariables) {
    }

    /**
     * Send now. Inside business hours it starts at once; outside them it waits for the next opening (status scheduled),
     * and {@link BroadcastTick} starts it then, so replies come in while reps are at work.
     */
    @Transactional
    public Map<String, Object> send(UserRef caller, UUID id) {
        access.requireAdmin(caller);
        State state = lock(id);
        requireOwner(caller, state.createdBy());
        if (!"draft".equals(state.status()) && !"scheduled".equals(state.status())) {
            throw ApiException.conflict("not_sendable", "Only a draft or a scheduled broadcast can be sent");
        }
        Instant now = clock.instant();
        if (!hours.isOpen(now)) {
            jdbc.update("UPDATE broadcast SET status = 'scheduled', scheduled_at = ?, updated_at = ? WHERE id = ?",
                    Timestamp.from(hours.nextOpening(now)), Timestamp.from(now), id);
            return find(id);
        }
        start(state, creator(state.createdBy()), now);
        return find(id);
    }

    /**
     * Schedules a draft (or moves a scheduled one) to a time in the future. The audience is resolved when it starts, not
     * now. A time outside business hours is kept: the tick starts it at the next opening after it.
     */
    @Transactional
    public Map<String, Object> schedule(UserRef caller, UUID id, Instant at) {
        access.requireAdmin(caller);
        State state = lock(id);
        requireOwner(caller, state.createdBy());
        if (!"draft".equals(state.status()) && !"scheduled".equals(state.status())) {
            throw ApiException.conflict("not_schedulable", "Only a draft or a scheduled broadcast can be scheduled");
        }
        Instant now = clock.instant();
        if (at == null || !at.isAfter(now)) {
            throw ApiException.badRequest("bad_time", "Choose a time in the future");
        }
        sendableTemplate(state.templateId(), state.phoneNumberId());
        jdbc.update("UPDATE broadcast SET status = 'scheduled', scheduled_at = ?, updated_at = ? WHERE id = ?",
                Timestamp.from(at), Timestamp.from(now), id);
        return find(id);
    }

    /**
     * Starts a scheduled broadcast that is due, as its creator (the tick has no signed-in user). The caller checks business
     * hours. Throws ApiException when it can't start; the tick decides what that means.
     */
    @Transactional
    public void startScheduled(UUID id, Instant now) {
        State state = lock(id);
        if (!"scheduled".equals(state.status())) {
            return;
        }
        start(state, creator(state.createdBy()), now);
    }

    /**
     * A scheduled broadcast that can't start (no template, nobody left in the audience, no room in the number's limit)
     * fails with the reason. One that had started sending is paused instead: its sent messages stay, and the sender can
     * retry or cancel it.
     */
    @Transactional
    public void failScheduled(UUID id, String reason, Instant now) {
        int paused = jdbc.update("UPDATE broadcast SET status = 'paused', paused_reason = ?, updated_at = ? "
                + "WHERE id = ? AND status = 'scheduled' AND total_recipients > 0", reason, Timestamp.from(now), id);
        if (paused == 0) {
            jdbc.update("UPDATE broadcast SET status = 'failed', paused_reason = ?, finished_at = ?, updated_at = ? "
                    + "WHERE id = ? AND status = 'scheduled'", reason, Timestamp.from(now), Timestamp.from(now), id);
        }
    }

    /**
     * Business hours ended while the broadcast was sending: it waits as scheduled for the next opening, with the rows it
     * has not reached still pending. The tick starts it again ({@link #startScheduled}) and the send job carries on.
     */
    public void waitForOpening(UUID id, Instant now) {
        jdbc.update("UPDATE broadcast SET status = 'scheduled', scheduled_at = ?, updated_at = ? WHERE id = ? AND status = 'sending'",
                Timestamp.from(hours.nextOpening(now)), Timestamp.from(now), id);
    }

    /**
     * Creates the recipient rows the first time (a retry or a resume finds them made), sets the broadcast sending and
     * queues the first batch. Runs inside the caller's transaction with the broadcast row locked.
     */
    private void start(State state, UserRef creator, Instant now) {
        Template template = sendableTemplate(state.templateId(), state.phoneNumberId());
        Integer existing = jdbc.queryForObject("SELECT count(*) FROM broadcast_recipient WHERE broadcast_id = ?", Integer.class, state.id());
        int total = existing == null ? 0 : existing;
        if (total == 0) {
            total = createRecipients(state, template, creator, now);
        } else {
            requireRoomForPending(state, now); // a resume or a retry: the rows still to send must fit what is left of the limit
        }
        try {
            jdbc.update("UPDATE broadcast SET status = 'sending', started_at = COALESCE(started_at, ?), finished_at = NULL, "
                            + "paused_reason = NULL, total_recipients = ?, updated_at = ? WHERE id = ?",
                    Timestamp.from(now), total, Timestamp.from(now), state.id());
        } catch (DuplicateKeyException e) {
            // ux_broadcast_one_sending: one broadcast sends at a time per tenant
            throw ApiException.conflict("another_sending", "Another broadcast is sending. Wait until it finishes.");
        }
        // A new round per start, so a retry's batches never share a key with the first pass (a time could repeat)
        queue(state.id(), java.util.concurrent.ThreadLocalRandom.current().nextLong(Long.MAX_VALUE), 0);
    }

    /** One row per contact who receives it, with the values frozen now, so a retry sends what the first pass would have */
    private int createRecipients(State state, Template template, UserRef creator, Instant now) {
        boolean marketing = "MARKETING".equals(template.category());
        // The size limit, and Meta's limit of the number when that is lower: the number may message only so many different
        // people in 24 hours, and a send past it fails row by row, after some people have been messaged and others not
        Optional<TierRoom> room = tierRoom(state.phoneNumberId(), now);
        boolean tierBinds = room.isPresent() && room.get().left() != null && room.get().left() < maxRecipients;
        int allowed = tierBinds ? room.get().left() : maxRecipients;
        if (tierBinds && allowed == 0) {
            throw tierLimit(room.get());
        }
        // An uploaded list: its rows that get it now. Its contacts are made only after the size checks pass.
        BroadcastUploadService.SendPlan plan = state.uploadId() == null ? null : uploads.plan(state.uploadId(), marketing);
        List<Member> filtered = plan == null ? audiences.members(creator, readAudience(state.audience()), marketing, allowed + 1) : List.of();
        int count = plan == null ? filtered.size() : plan.rows().size();
        if (count == 0) {
            throw ApiException.conflict("empty_audience", "Nobody in this audience can receive it now");
        }
        if (count > allowed) {
            if (tierBinds) {
                throw tierLimit(room.get());
            }
            throw ApiException.conflict("too_many_recipients",
                    "A broadcast can go to at most " + maxRecipients + " people for now. Narrow the audience.");
        }
        List<Member> members = plan == null ? filtered : uploads.materialise(plan, now);
        String tenant = tenant();
        Timestamp at = Timestamp.from(now);
        for (int i = 0; i < members.size(); i++) {
            Member m = members.get(i);
            // The upload's members come back in the plan's row order, so row i has the cells of plan row i
            Map<Integer, String> fileValues = plan == null ? Map.of() : fileValues(state.fileVariables(), plan.rows().get(i).cells());
            List<String> params = templates.fill(template, sources(m.contactId(), creator), fileValues).params();
            jdbc.update("INSERT INTO broadcast_recipient (tenant_id, broadcast_id, contact_id, phone, params, created_at) "
                    + "VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?)", tenant, state.id(), m.contactId(), m.phone(), writeJson(params), at);
        }
        return members.size();
    }

    /** Queues one batch. The key makes a second copy of the same batch a no-op. */
    public void queue(UUID broadcastId, long round, int seq) {
        jobs.enqueue(BroadcastSendJob.TYPE, new BroadcastSendJob.Payload(broadcastId.toString(), round, seq),
                broadcastId + ":" + round + ":" + seq, BroadcastSendJob.MAX_ATTEMPTS);
    }

    /** Scheduled, sending or paused → cancelled. Rows not yet sent stay pending and are never sent. */
    @Transactional
    public Map<String, Object> cancel(UserRef caller, UUID id) {
        access.requireAdmin(caller);
        State state = lock(id);
        requireOwner(caller, state.createdBy());
        if (!List.of("scheduled", "sending", "paused").contains(state.status())) {
            throw ApiException.conflict("not_cancellable", "Only a scheduled, sending or paused broadcast can be cancelled");
        }
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("UPDATE broadcast SET status = 'cancelled', finished_at = ?, updated_at = ? WHERE id = ?", now, now, id);
        return find(id);
    }

    /**
     * Sends again the failed rows whose error can succeed later (SendError.retryable; the marketing limit only after 24
     * hours), and, for a paused broadcast, the rows it had not reached. Refused when there is nothing to send.
     */
    @Transactional
    public Map<String, Object> retryFailed(UserRef caller, UUID id) {
        access.requireAdmin(caller);
        State state = lock(id);
        requireOwner(caller, state.createdBy());
        if (!"sent".equals(state.status()) && !"paused".equals(state.status())) {
            throw ApiException.conflict("not_retryable", "Only a sent or paused broadcast can be retried");
        }
        Instant now = clock.instant();
        int reset = jdbc.update("UPDATE broadcast_recipient SET status = 'pending', sent_at = NULL, error_code = NULL, error_title = NULL "
                        + "WHERE broadcast_id = ? AND status = 'failed' AND error_code = ANY(CAST(? AS int[])) "
                        + "AND (error_code <> ? OR sent_at < ?)", id, intArray(SendError.RETRYABLE), SendError.MARKETING_LIMIT,
                Timestamp.from(now.minus(SendError.MARKETING_LIMIT_WAIT)));
        Integer pending = jdbc.queryForObject("SELECT count(*) FROM broadcast_recipient WHERE broadcast_id = ? AND status = 'pending' "
                + "AND sent_at IS NULL", Integer.class, id);
        if (reset == 0 && (pending == null || pending == 0)) {
            throw ApiException.conflict("nothing_to_retry", "No failed message can be sent again now");
        }
        if (!hours.isOpen(now)) {
            jdbc.update("UPDATE broadcast SET status = 'scheduled', scheduled_at = ?, paused_reason = NULL, updated_at = ? WHERE id = ?",
                    Timestamp.from(hours.nextOpening(now)), Timestamp.from(now), id);
            return find(id);
        }
        start(state, creator(state.createdBy()), now);
        return find(id);
    }

    /** Marks a sending broadcast sent once no row is left to send. Called by the last batch and by the tick. */
    public boolean finishIfDone(UUID id, Instant now) {
        return jdbc.update("UPDATE broadcast SET status = 'sent', finished_at = ?, updated_at = ? WHERE id = ? AND status = 'sending' "
                + "AND NOT EXISTS (SELECT 1 FROM broadcast_recipient WHERE broadcast_id = ? AND status = 'pending')",
                Timestamp.from(now), Timestamp.from(now), id, id) > 0;
    }

    /**
     * Tells managers and admins how far a broadcast has got (SSE {@code broadcast.progress}: id, status, sent, failed,
     * pending). The send job calls it at most every 2 seconds and after each batch; sent counts every row that went out.
     */
    public void publishProgress(UUID id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT b.status, "
                + "count(r.id) FILTER (WHERE r.status IN ('sent','delivered','read','replied')) AS sent, "
                + "count(r.id) FILTER (WHERE r.status = 'failed') AS failed, "
                + "count(r.id) FILTER (WHERE r.status = 'pending') AS pending "
                + "FROM broadcast b LEFT JOIN broadcast_recipient r ON r.broadcast_id = b.id WHERE b.id = ? GROUP BY b.status",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", id);
                    m.put("status", rs.getString("status"));
                    m.put("sent", rs.getInt("sent"));
                    m.put("failed", rs.getInt("failed"));
                    m.put("pending", rs.getInt("pending"));
                    return m;
                }, id);
        if (!rows.isEmpty()) {
            events.publishEvent(LiveEvent.toManagers(tenant(), "broadcast.progress", rows.get(0)));
        }
    }

    /** Stops a sending broadcast with the reason the sender sees (a broken template or token) */
    public void pause(UUID id, String reason, Instant now) {
        jdbc.update("UPDATE broadcast SET status = 'paused', paused_reason = ?, updated_at = ? WHERE id = ? AND status = 'sending'",
                reason, Timestamp.from(now), id);
    }

    /**
     * Rows whose send started long ago and never got a Meta id: the service stopped between asking Meta and writing the
     * answer. Meta may or may not have sent it, so it is not sent again (nobody gets it twice); it is failed as
     * {@link SendError#NOT_CONFIRMED}, which "Retry failed" leaves alone.
     */
    public int failUnconfirmed(Instant now) {
        return jdbc.update("UPDATE broadcast_recipient SET status = 'failed', error_title = ? WHERE status = 'pending' "
                        + "AND message_id IS NULL AND sent_at < ?", SendError.NOT_CONFIRMED,
                Timestamp.from(now.minus(UNCONFIRMED_AFTER)));
    }

    /** The recipients of one broadcast, newest status first, optionally of one status; phones masked */
    public Map<String, Object> recipients(UserRef caller, UUID id, String status, int page, int size) {
        find(id);
        int pageSize = Math.max(1, Math.min(size, 100));
        int offset = Math.max(0, page) * pageSize;
        boolean filtered = status != null && !status.isBlank();
        String where = " WHERE br.broadcast_id = ?" + (filtered ? " AND br.status = ?" : "");
        List<Object> args = new java.util.ArrayList<>(List.of(id));
        if (filtered) {
            args.add(status);
        }
        Integer total = jdbc.queryForObject("SELECT count(*) FROM broadcast_recipient br" + where, Integer.class, args.toArray());
        args.add(pageSize);
        args.add(offset);
        List<Map<String, Object>> rows = jdbc.query("SELECT br.id, br.contact_id, c.name, br.phone, br.status, br.error_code, "
                + "br.error_title, br.sent_at, br.delivered_at, br.read_at, br.replied_at, br.deal_id FROM broadcast_recipient br "
                + "LEFT JOIN contacts c ON c.id = br.contact_id" + where + " ORDER BY c.name NULLS LAST, br.id LIMIT ? OFFSET ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("contactId", rs.getObject("contact_id", UUID.class));
                    m.put("name", rs.getString("name"));
                    m.put("phone", mask(rs.getString("phone")));
                    m.put("status", rs.getString("status"));
                    m.put("errorCode", rs.getObject("error_code"));
                    m.put("errorTitle", rs.getString("error_title"));
                    m.put("sentAt", instant(rs, "sent_at"));
                    m.put("deliveredAt", instant(rs, "delivered_at"));
                    m.put("readAt", instant(rs, "read_at"));
                    m.put("repliedAt", instant(rs, "replied_at"));
                    m.put("dealId", rs.getObject("deal_id", UUID.class));
                    return m;
                }, args.toArray());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total == null ? 0 : total);
        out.put("page", Math.max(0, page));
        out.put("size", pageSize);
        out.put("items", rows);
        return out;
    }

    /** The message as the customer reads it: the template body with the frozen values in variable order */
    public static String shownText(Template template, List<String> params) {
        String text = template.body();
        List<TemplateService.Variable> vars = template.variables().stream()
                .sorted(java.util.Comparator.comparingInt(TemplateService.Variable::index)).toList();
        for (int i = 0; i < vars.size() && i < params.size(); i++) {
            text = text.replace("{{" + vars.get(i).index() + "}}", params.get(i));
        }
        return text;
    }

    private State lock(UUID id) {
        List<State> rows = jdbc.query("SELECT id, status, created_by, template_id, phone_number_id, audience::text AS audience, "
                        + "(SELECT bu.id FROM broadcast_upload bu WHERE bu.broadcast_id = broadcast.id) AS upload_id, "
                        + "file_variables::text AS file_variables FROM broadcast WHERE id = ? FOR UPDATE",
                (rs, i) -> new State(rs.getObject("id", UUID.class), rs.getString("status"), rs.getObject("created_by", UUID.class),
                        rs.getObject("template_id", UUID.class), rs.getString("phone_number_id"), rs.getString("audience"),
                        rs.getObject("upload_id", UUID.class), fileVariablesOf(rs.getString("file_variables"))), id);
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        return rows.get(0);
    }

    /** The broadcast's creator, whose branches and first name the audience and the values use */
    private UserRef creator(UUID userId) {
        List<String> roles = jdbc.queryForList("SELECT role FROM common.users WHERE id = ? AND tenant_id = ?", String.class, userId, tenant());
        if (roles.isEmpty()) {
            throw ApiException.conflict("creator_missing", "The person who made this broadcast no longer has an account");
        }
        return new UserRef(userId, roles.get(0));
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Could not store the values");
        }
    }

    private static String intArray(java.util.Collection<Integer> values) {
        return values.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(",", "{", "}"));
    }

    // ---- Meta's messaging limit of the number (plan 17, Risks) ----

    /** Meta's tier of a number and how many different people it may still message in the next 24 hours; left is null for no limit */
    record TierRoom(String tier, int perDay, Integer left) {
    }

    /**
     * What is left of the limit now, or empty when Meta can't say (the size limit then stands alone). Meta's limit is the
     * business portfolio's, shared by its numbers, so people already messaged in the last 24 hours count from every number
     * of the tenant: the contacts of broadcast rows that went out, and of any bot template (a booking reminder, a
     * missed-call message). A person counts once however many messages they got. This over-counts a template sent inside
     * a customer-service window (Meta doesn't count it) and misses what another tool sends from the portfolio.
     */
    Optional<TierRoom> tierRoom(String phoneNumberId, Instant now) {
        return tiers.of(phoneNumberId).map(limit -> {
            if (limit.perDay() == Integer.MAX_VALUE) {
                return new TierRoom(limit.tier(), limit.perDay(), null);
            }
            Timestamp since = Timestamp.from(now.minus(java.time.Duration.ofHours(24)));
            Integer messaged = jdbc.queryForObject("SELECT count(*) FROM ("
                    + "SELECT r.contact_id FROM broadcast_recipient r "
                    + "WHERE r.sent_at > ? AND r.status IN ('sent', 'delivered', 'read', 'replied') "
                    + "UNION SELECT c.contact_id FROM messages m JOIN conversations c ON c.id = m.conversation_id "
                    + "WHERE m.sender_type = 'bot' AND m.content_type = 'template' AND m.created_at > ?) x",
                    Integer.class, since, since);
            return new TierRoom(limit.tier(), limit.perDay(), Math.max(0, limit.perDay() - (messaged == null ? 0 : messaged)));
        });
    }

    private static Map<String, Object> tierView(TierRoom room) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tier", room.tier());
        m.put("perDay", room.left() == null ? null : room.perDay());
        m.put("left", room.left());
        return m;
    }

    private static ApiException tierLimit(TierRoom room) {
        return ApiException.conflict("tier_limit", "WhatsApp lets this number message " + room.left() + " more "
                + (room.left() == 1 ? "person" : "people") + " in the next 24 hours (its limit is " + room.perDay()
                + " a day). Narrow the audience, or send later.");
    }

    /** A resume or a retry sends the rows still pending, so they must fit what is left of the number's limit */
    private void requireRoomForPending(State state, Instant now) {
        Optional<TierRoom> room = tierRoom(state.phoneNumberId(), now);
        if (room.isEmpty() || room.get().left() == null) {
            return;
        }
        Integer pending = jdbc.queryForObject("SELECT count(*) FROM broadcast_recipient WHERE broadcast_id = ? AND status = 'pending' "
                + "AND sent_at IS NULL", Integer.class, state.id());
        if (pending != null && pending > room.get().left()) {
            throw tierLimit(room.get());
        }
    }

    private int recipientCount(UUID id) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM broadcast_recipient WHERE broadcast_id = ?", Integer.class, id);
        return n == null ? 0 : n;
    }

    // ---- Helpers ----

    private void validate(UserRef caller, BroadcastRequest r) {
        if (r.name() == null || r.name().isBlank() || r.name().trim().length() > 120) {
            throw ApiException.badRequest("bad_name", "Give the broadcast a name of up to 120 characters");
        }
        if (r.templateId() == null) {
            throw ApiException.badRequest("template_required", "Choose a template");
        }
        Template template = sendableTemplate(r.templateId(), r.phoneNumberId());
        if (r.uploadId() != null) {
            if (!uploads.exists(r.uploadId())) {
                throw ApiException.notFound();
            }
            checkFileVariables(r.fileVariables(), template, uploads.columnCount(r.uploadId()));
            return;
        }
        if (r.fileVariables() != null && !r.fileVariables().isEmpty()) {
            throw ApiException.badRequest("file_variables_need_upload", "Only a list from a file can fill a variable from its columns");
        }
        // Checks the filters, including that the branches are the sender's
        audiences.count(caller, r.audience(), true);
    }

    /**
     * A variable may take a file column (plan 26, phase 5) unless it shows an appointment: those come from bookings, so
     * the file can't say them. The column must exist in the file.
     */
    private static void checkFileVariables(Map<String, Integer> mapping, Template template, int columns) {
        if (mapping == null) {
            return;
        }
        mapping.forEach((key, column) -> {
            TemplateService.Variable v = variableOf(key, template);
            if (v.source().startsWith("APPOINTMENT_")) {
                throw ApiException.badRequest("file_variable_appointment",
                        "{{" + key + "}} shows an appointment, so it can't come from a column of the file");
            }
            if (column == null || column < 0 || column >= columns) {
                throw ApiException.badRequest("file_column_unknown", "The file has no column " + column + " for {{" + key + "}}");
            }
        });
    }

    private static TemplateService.Variable variableOf(String key, Template template) {
        int index;
        try {
            index = Integer.parseInt(key);
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("file_variable_unknown", "The template has no variable " + key);
        }
        return template.variables().stream().filter(x -> x.index() == index).findFirst()
                .orElseThrow(() -> ApiException.badRequest("file_variable_unknown", "The template has no variable {{" + key + "}}"));
    }

    private String fileVariablesJson(Map<String, Integer> mapping) {
        return mapping == null || mapping.isEmpty() ? null : writeJson(mapping);
    }

    private Map<String, Integer> fileVariablesOf(String text) {
        if (text == null) {
            return Map.of();
        }
        try {
            return json.readValue(text, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Integer>>() {});
        } catch (Exception e) {
            throw new IllegalStateException("Stored file variables are not readable");
        }
    }

    /** The values a row's file columns give the variables it fills (a blank or missing cell gives the variable's default) */
    private static Map<Integer, String> fileValues(Map<String, Integer> mapping, List<String> cells) {
        Map<Integer, String> out = new HashMap<>();
        if (mapping != null) {
            mapping.forEach((key, column) -> out.put(Integer.parseInt(key),
                    column < cells.size() ? Objects.toString(cells.get(column), "") : ""));
        }
        return out;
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
        requireOwner(caller, (UUID) broadcast.get("createdBy"));
    }

    private void requireOwner(UserRef caller, UUID createdBy) {
        if (!caller.isAdmin() && !caller.id().equals(createdBy)) {
            throw ApiException.forbidden("not_your_broadcast", "Only the person who made this broadcast, or an admin, can change it");
        }
    }

    /** The values for each template source, for one contact: their first name, their latest lead's product and doctor */
    Map<String, String> sources(UUID contactId, UserRef caller) {
        return sources(contactId, null, caller);
    }

    /**
     * The same, for a contact that may not exist yet (a number from an uploaded list). A blank contact name falls back to
     * {@code fallbackName}, the name in the file, which is also the name the send gives the contact.
     */
    Map<String, String> sources(UUID contactId, String fallbackName, UserRef caller) {
        Map<String, String> out = new HashMap<>();
        out.put("REP_FIRST_NAME", firstName(first(jdbc.queryForList("SELECT name FROM common.users WHERE id = ?", String.class, caller.id()))));
        String contactName = contactId == null ? null
                : first(jdbc.queryForList("SELECT name FROM contacts WHERE id = ?", String.class, contactId));
        out.put("CUSTOMER_FIRST_NAME", firstName(contactName == null || contactName.isBlank() ? fallbackName : contactName));
        out.put("PRODUCT", contactId == null ? null : first(jdbc.queryForList(
                "SELECT COALESCE(s.label, d.product) FROM deals d LEFT JOIN skill s ON s.type = 'PRODUCT' AND s.code = d.product "
                        + "WHERE d.contact_id = ? AND d.product IS NOT NULL ORDER BY d.created_at DESC LIMIT 1", String.class, contactId)));
        out.put("DOCTOR", contactId == null ? null : first(jdbc.queryForList(
                "SELECT doc.name FROM deals d JOIN doctor doc ON doc.id = d.doctor_id WHERE d.contact_id = ? "
                        + "ORDER BY d.created_at DESC LIMIT 1", String.class, contactId)));
        out.put("BUSINESS_NAME", first(jdbc.queryForList(
                "SELECT display_name FROM common.tenant_schemas WHERE tenant_id = ?", String.class, tenant())));
        java.util.List<java.util.UUID> branches = contactId == null ? java.util.List.of() : jdbc.queryForList("SELECT branch_id FROM conversations WHERE contact_id = ? "
                + "ORDER BY last_inbound_at DESC NULLS LAST, created_at DESC LIMIT 1", java.util.UUID.class, contactId);
        out.putAll(BranchService.templateValues(jdbc, branches.isEmpty() ? null : branches.get(0)));
        out.putAll(TemplateVariableService.sendValues(jdbc));
        return out;
    }

    private static final String SELECT = "SELECT b.id, b.name, b.template_id, t.name AS template_name, t.language AS template_language, "
            + "t.category, b.phone_number_id, wc.label AS number_label, b.audience::text AS audience, b.audience_kind, b.file_variables::text AS file_variables, "
            + "(SELECT bu.id FROM broadcast_upload bu WHERE bu.broadcast_id = b.id) AS upload_id, b.status, b.scheduled_at, "
            + "b.started_at, b.finished_at, b.paused_reason, b.total_recipients, b.created_by, u.name AS created_by_name, b.created_at, "
            + "b.updated_at, r.sent, r.delivered, r.read, r.replied, r.failed, r.pending, r.leads, r.won "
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
            + "count(*) FILTER (WHERE status = 'pending') AS pending, "
            // Leads its replies opened or reused, and how many of those are won (the last step of the funnel)
            + "count(*) FILTER (WHERE deal_id IS NOT NULL) AS leads, "
            + "count(*) FILTER (WHERE deal_id IN (SELECT d.id FROM deals d WHERE d.status = 'won')) AS won "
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
        m.put("audienceKind", rs.getString("audience_kind"));
        m.put("fileVariables", fileVariablesOf(rs.getString("file_variables")));
        m.put("uploadId", rs.getObject("upload_id", UUID.class));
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
        for (String k : List.of("sent", "delivered", "read", "replied", "failed", "pending", "leads", "won")) {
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
