package com.kvs.crm.campaign.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.campaign.upload.UploadError;
import com.kvs.crm.campaign.upload.UploadReadResult;
import com.kvs.crm.campaign.upload.UploadReader;
import com.kvs.crm.campaign.upload.UploadRow;
import com.kvs.crm.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A broadcast to a list the admin uploaded (docs/plans/26-broadcast-upload.md, phase 2): reads the file, stores its rows,
 * re-derives them when the phone or name column changes, records who agreed to the messages, and reads the rows back.
 *
 * <p>Only the file's own state is stored (ready, invalid, duplicate). Whether a number is opted out, known or was sent to
 * recently is read from {@code contacts} and {@code broadcast_recipient} on every call, so the counts never go stale.
 * Sending (phase 3) is not here. Writes are admin only, as {@link BroadcastService#create} is.
 */
@Service
public class BroadcastUploadService {

    /** How many rows the upload response carries for the screen; the rows list pages through the rest */
    public static final int PREVIEW_ROWS = 20;
    /** An upload that no draft has taken is removed after this long */
    public static final Duration RETENTION = Duration.ofHours(24);
    private static final int MAX_PAGE_SIZE = 500;
    private static final int MAX_SOURCE_CHARS = 300;

    /** A file as sent: the bytes, the branch, the sheet and columns the user chose, and an earlier upload this one replaces */
    public record UploadInput(String fileName, byte[] bytes, UUID branchId, String sheet, Integer phoneColumn,
                              Integer nameColumn, UUID replaces) {}

    /** Changes to a stored upload: a column (zero-based) or the branch; null keeps the current one */
    public record Adjustment(Integer phoneColumn, Integer nameColumn, UUID branchId) {}

    /** The states a row can show. The first three are the file's own; the rest come from contacts. */
    public static final String INVALID = "invalid";
    public static final String DUPLICATE = "duplicate";
    public static final String READY = "ready";
    public static final String NEEDS_CONSENT = "needsConsent";
    public static final String OPTED_OUT = "optedOut";
    public static final String RECENTLY_SENT = "recentlySent";

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final LeadAccess access;
    private final AudienceQuery audiences;
    private final Clock clock;
    private final TransactionTemplate tx;

    public BroadcastUploadService(JdbcTemplate jdbc, ObjectMapper json, LeadAccess access, AudienceQuery audiences,
                                  PlatformTransactionManager transactions, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.access = access;
        this.audiences = audiences;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    /** The API error for a file the reader refused. Exhaustive over {@link UploadError}: a new value will not compile until it has one. */
    public static ApiException refusal(UploadError error) {
        return switch (error) {
            case EMPTY -> ApiException.badRequest("upload_empty", "The file has no rows to read");
            case TOO_LARGE -> new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "too_large", "The file is larger than 5 MB. Split it into smaller files.");
            case UNSUPPORTED_FORMAT -> ApiException.badRequest("unsupported_format", "Save it as Excel (.xlsx or .xls) or CSV, then try again");
            case PASSWORD_PROTECTED -> ApiException.badRequest("password_protected", "Remove the password from the file, then try again");
            case UNREADABLE -> ApiException.badRequest("unreadable", "We could not read this file");
            case NO_VISIBLE_SHEET -> ApiException.badRequest("no_visible_sheet", "The file has no sheet we can read");
            case TOO_MANY_ROWS -> ApiException.badRequest("too_many_rows", "A file can have at most 5,000 rows. Split it and upload each part.");
            case TOO_MANY_COLUMNS -> ApiException.badRequest("too_many_columns", "A file can have at most 50 columns");
        };
    }

    /** Reads the file, stores its rows as one unattached upload, and returns what the screen needs. */
    public Map<String, Object> upload(UserRef caller, UploadInput in, boolean marketing) {
        access.requireAdmin(caller);
        requireBranch(caller, in.branchId());
        Integer sending = jdbc.queryForObject("SELECT count(*) FROM broadcast WHERE status = 'sending'", Integer.class);
        if (sending != null && sending > 0) {
            throw ApiException.conflict("broadcast_sending", "A broadcast is sending. Uploads wait until it finishes.");
        }
        UploadReadResult read = UploadReader.read(in.bytes(), in.sheet(), in.phoneColumn(), in.nameColumn());
        if (!read.ok()) {
            throw refusal(read.error());
        }
        UUID id = tx.execute(status -> {
            if (in.replaces() != null) {
                deleteUnattached(in.replaces());
            }
            UUID newId = UUID.randomUUID();
            jdbc.update("INSERT INTO broadcast_upload (id, tenant_id, file_name, sheet_name, columns, has_header, phone_column, "
                            + "name_column, branch_id, row_count, uploaded_by, created_at) "
                            + "VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?, ?, ?, ?)",
                    newId, tenant(), fileName(in.fileName()), read.sheetName(), writeJson(columnViews(read.columns())),
                    read.hasHeader(), read.phoneColumn(), read.nameColumn(), in.branchId(), read.rows().size(),
                    caller.id(), Timestamp.from(clock.instant()));
            insertRows(newId, read.rows());
            return newId;
        });
        Map<String, Object> view = view(id, marketing);
        view.put("sheets", read.sheetNames());
        return view;
    }

    /** The upload as the screen shows it: its columns, consent, the counts by state, and the first rows */
    public Map<String, Object> view(UserRef caller, UUID id, boolean marketing) {
        access.requireAdmin(caller);
        return view(id, marketing);
    }

    /**
     * Changes the phone or name column, or the branch, and classifies the stored rows again. The file is not read again:
     * every column of every row was stored at upload, so the result is the same as a fresh read with the same choices.
     */
    public Map<String, Object> adjust(UserRef caller, UUID id, Adjustment adjustment, boolean marketing) {
        access.requireAdmin(caller);
        Stored stored = load(id);
        UUID branch = adjustment.branchId() == null ? stored.branchId() : adjustment.branchId();
        requireBranch(caller, branch);
        Integer phone = adjustment.phoneColumn() != null ? adjustment.phoneColumn() : stored.phoneColumn();
        Integer name = adjustment.nameColumn() != null ? adjustment.nameColumn() : stored.nameColumn();
        UploadReadResult again = UploadReader.rederive(stored.columns(), stored.hasHeader(), rowsOf(id), phone, name);
        tx.executeWithoutResult(status -> {
            jdbc.update("UPDATE broadcast_upload SET phone_column = ?, name_column = ?, branch_id = ? WHERE id = ?",
                    again.phoneColumn(), again.nameColumn(), branch, id);
            jdbc.update("DELETE FROM broadcast_upload_row WHERE upload_id = ?", id);
            insertRows(id, again.rows());
        });
        return view(id, marketing);
    }

    /** Records that the uploader confirmed these people agreed to get WhatsApp messages, and where they agreed */
    public Map<String, Object> confirmConsent(UserRef caller, UUID id, String source, boolean marketing) {
        access.requireAdmin(caller);
        load(id);
        String text = source == null ? "" : source.trim();
        if (text.isEmpty()) {
            throw ApiException.badRequest("consent_source_required", "Write where they agreed, for example \"Camp form, 8 Dec\"");
        }
        if (text.length() > MAX_SOURCE_CHARS) {
            throw ApiException.badRequest("consent_source_too_long", "Keep the source to " + MAX_SOURCE_CHARS + " characters");
        }
        jdbc.update("UPDATE broadcast_upload SET consent_confirmed_by = ?, consent_confirmed_at = ?, consent_source = ? WHERE id = ?",
                caller.id(), Timestamp.from(clock.instant()), text, id);
        return view(id, marketing);
    }

    /** Takes back the consent confirmation: the people who were not known go back to "needs consent" */
    public Map<String, Object> withdrawConsent(UserRef caller, UUID id, boolean marketing) {
        access.requireAdmin(caller);
        load(id);
        jdbc.update("UPDATE broadcast_upload SET consent_confirmed_by = NULL, consent_confirmed_at = NULL, consent_source = NULL WHERE id = ?", id);
        return view(id, marketing);
    }

    /** The rows in one state (or all when state is null), one page at a time, with the reason each row has */
    public Map<String, Object> rows(UserRef caller, UUID id, String state, boolean marketing, int page, int size) {
        access.requireAdmin(caller);
        List<Classified> all = classified(id, marketing);
        List<Classified> matching = all.stream().filter(c -> state == null || state.isBlank() || c.shown().equals(state)).toList();
        int pageSize = Math.max(1, Math.min(size, MAX_PAGE_SIZE));
        int from = Math.min(Math.max(page, 0) * pageSize, matching.size());
        int to = Math.min(from + pageSize, matching.size());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Classified c : matching.subList(from, to)) {
            out.add(rowView(c));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("total", matching.size());
        body.put("page", Math.max(page, 0));
        body.put("size", pageSize);
        body.put("rows", out);
        return body;
    }

    /**
     * The rows in one state as a CSV file for the uploader. Every text cell that starts with a formula character (= + - @,
     * tab or carriage return) is prefixed with an apostrophe, so opening the file in a spreadsheet can't run it.
     */
    public String csv(UserRef caller, UUID id, String state, boolean marketing) {
        access.requireAdmin(caller);
        StringBuilder out = new StringBuilder("\"Row\",\"Phone in the file\",\"Phone (country code, no +)\",\"Name\",\"State\",\"Reason\"\r\n");
        for (Classified c : classified(id, marketing)) {
            if (state != null && !state.isBlank() && !c.shown().equals(state)) {
                continue;
            }
            UploadRow r = c.row();
            String digits = r.phone() == null ? "" : r.phone().substring(1);
            out.append(r.rowNumber()).append(',')
                    .append(csvCell(r.rawPhone())).append(',')
                    .append(csvCell(digits)).append(',')
                    .append(csvCell(r.name())).append(',')
                    .append(csvCell(c.shown())).append(',')
                    .append(csvCell(r.reason().name()))
                    .append("\r\n");
        }
        return out.toString();
    }

    /** Removes an upload that no draft has taken ("Use a different file") */
    public void delete(UserRef caller, UUID id) {
        access.requireAdmin(caller);
        Stored stored = load(id);
        if (stored.attached()) {
            throw ApiException.conflict("upload_in_use", "A draft broadcast uses this list. Remove the draft's list first.");
        }
        jdbc.update("DELETE FROM broadcast_upload WHERE id = ?", id);
    }

    /** Removes the uploads no draft took within the retention period. Called by the broadcast tick. */
    public int purgeUnattached(Instant now) {
        return jdbc.update("DELETE FROM broadcast_upload WHERE broadcast_id IS NULL AND created_at < ?",
                Timestamp.from(now.minus(RETENTION)));
    }

    /** True when this tenant has an unattached upload the purge has work for */
    public boolean hasUnattached() {
        Boolean any = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM broadcast_upload WHERE broadcast_id IS NULL)", Boolean.class);
        return Boolean.TRUE.equals(any);
    }

    // ---- Classification ----

    /** One stored row with the state it shows now */
    private record Classified(UploadRow row, String shown, boolean newNumber, Known known) {}

    /** What contacts say about one number: opted out, known (consent), and sent to in the last 7 days */
    private record Known(String digits, boolean optedOut, boolean consented, boolean recent, UUID contactId, String name) {}

    private List<Classified> classified(UUID id, boolean marketing) {
        Stored stored = load(id);
        List<UploadRow> rows = rowsOf(id);
        Map<String, Known> known = knownContacts(rows, marketing);
        List<Classified> out = new ArrayList<>(rows.size());
        for (UploadRow row : rows) {
            Known k = row.phone() == null ? null : known.get(row.phone().substring(1));
            // A number nobody has written in from: it needs the uploader's confirmation whether or not it was given
            boolean newNumber = row.state() == UploadRow.State.READY && (k == null || !k.consented()) && (k == null || !k.optedOut());
            out.add(new Classified(row, shown(row, k, stored.confirmed()), newNumber, k));
        }
        return out;
    }

    /**
     * The state a row shows. Order matters: invalid and repeated rows first, then opted out (which no consent can undo),
     * then unknown or unconsented numbers (ready only once the uploader has confirmed), then recently sent.
     */
    static String shown(UploadRow row, Known known, boolean confirmed) {
        if (row.state() == UploadRow.State.INVALID) {
            return INVALID;
        }
        if (row.state() == UploadRow.State.DUPLICATE) {
            return DUPLICATE;
        }
        if (known == null) {
            return confirmed ? READY : NEEDS_CONSENT;
        }
        if (known.optedOut()) {
            return OPTED_OUT;
        }
        if (!known.consented()) {
            return confirmed ? READY : NEEDS_CONSENT;
        }
        return known.recent() ? RECENTLY_SENT : READY;
    }

    private Map<String, Known> knownContacts(List<UploadRow> rows, boolean marketing) {
        List<String> digits = rows.stream()
                .filter(r -> r.state() == UploadRow.State.READY && r.phone() != null)
                .map(r -> r.phone().substring(1))
                .distinct()
                .toList();
        Map<String, Known> out = new HashMap<>();
        if (digits.isEmpty()) {
            return out;
        }
        // Digits only, so the array literal needs no escaping
        String array = "{" + String.join(",", digits) + "}";
        Timestamp since = Timestamp.from(clock.instant().minus(AudienceQuery.FREQUENCY_CAP));
        List<Known> found = jdbc.query("SELECT c.id AS contact_id, c.name AS contact_name, c.phone_normalized AS digits, "
                        + "c.opted_out_at IS NOT NULL AS opted_out, "
                        + "c.consent_at IS NOT NULL AS consented, "
                        + "(CAST(? AS boolean) AND EXISTS (SELECT 1 FROM broadcast_recipient br JOIN broadcast b ON b.id = br.broadcast_id "
                        + "LEFT JOIN whatsapp_template t ON t.id = b.template_id WHERE br.contact_id = c.id AND br.status <> 'failed' "
                        + "AND br.created_at > ? AND COALESCE(t.category, 'MARKETING') = 'MARKETING')) AS recent "
                        + "FROM contacts c WHERE c.phone_normalized = ANY(CAST(? AS text[]))",
                (rs, i) -> new Known(rs.getString("digits"), rs.getBoolean("opted_out"), rs.getBoolean("consented"),
                        rs.getBoolean("recent"), rs.getObject("contact_id", UUID.class), rs.getString("contact_name")),
                marketing, since, array);
        for (Known k : found) {
            out.put(k.digits(), k);
        }
        return out;
    }

    // ---- Sending (phase 3) ----

    /** A row that gets the message: its phone and name, the contact it matches (null for a number nobody has written from), and
     *  whether that contact still needs the uploader's consent stamped on it */
    public record SendRow(String phone, String name, UUID contactId, boolean stamp, List<String> cells) {}

    /** The rows that get the message, with the branch the upload belongs to and the consent its uploader confirmed */
    public record SendPlan(UUID uploadId, UUID branchId, Instant consentAt, String consentSource, List<SendRow> rows) {}

    /**
     * The rows that get the message now, classified against contacts at this moment: an opted-out number since the upload is
     * left out. Writes nothing; the send calls {@link #materialise} only after its size checks pass.
     */
    public SendPlan plan(UUID uploadId, boolean marketing) {
        Stored stored = load(uploadId);
        List<SendRow> rows = new ArrayList<>();
        for (Classified c : classified(uploadId, marketing)) {
            if (!READY.equals(c.shown())) {
                continue;
            }
            Known k = c.known();
            rows.add(new SendRow(c.row().phone(), c.row().name(), k == null ? null : k.contactId(), k != null && !k.consented(),
                    c.row().cells()));
        }
        return new SendPlan(uploadId, stored.branchId(), stored.confirmedAt(), stored.consentSource(), rows);
    }

    /**
     * Makes the contacts the send needs: a new number gets a contact with the consent the uploader confirmed, a known contact
     * with no consent is stamped with it, and a blank name takes the file's name. Every contact gets a conversation at the
     * upload's branch. Runs inside the send's transaction.
     */
    public List<AudienceQuery.Member> materialise(SendPlan plan, Instant now) {
        String tenant = tenant();
        Timestamp at = Timestamp.from(now);
        List<AudienceQuery.Member> out = new ArrayList<>(plan.rows().size());
        for (SendRow row : plan.rows()) {
            UUID contactId = row.contactId() == null ? insertContact(tenant, row, plan, at) : row.contactId();
            if (row.contactId() != null && row.stamp()) {
                stamp(contactId, plan, at);
            }
            String name = row.name() == null || row.name().isBlank() ? null : row.name().trim();
            if (name != null) {
                jdbc.update("UPDATE contacts SET name = ?, updated_at = ? WHERE id = ? AND (name IS NULL OR btrim(name) = '')",
                        name, at, contactId);
            }
            jdbc.update("INSERT INTO conversations (tenant_id, contact_id, branch_id, status, created_at, updated_at) "
                    + "VALUES (?, ?, ?, 'open', ?, ?) ON CONFLICT (contact_id, branch_id) DO NOTHING",
                    tenant, contactId, plan.branchId(), at, at);
            out.add(new AudienceQuery.Member(contactId, name, row.phone(), null));
        }
        return out;
    }

    /** A new number gets a contact. Another send, or an inbound message, may have made it meanwhile: then that contact is used. */
    private UUID insertContact(String tenant, SendRow row, SendPlan plan, Timestamp at) {
        if (plan.consentAt() == null) {
            throw new IllegalStateException("A number is only sent to when its uploader confirmed consent");
        }
        String name = row.name() == null || row.name().isBlank() ? null : row.name().trim();
        jdbc.update("INSERT INTO contacts (tenant_id, phone, name, consent_at, consent_source, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (phone_normalized) WHERE phone_normalized <> '' DO NOTHING",
                tenant, row.phone(), name, Timestamp.from(plan.consentAt()), plan.consentSource(), at, at);
        return jdbc.queryForObject("SELECT id FROM contacts WHERE phone_normalized = ?", UUID.class,
                row.phone().replaceAll("\\D", ""));
    }

    /** A contact with no consent gets the uploader's, unless they opted out since (the classifier would have left them out) */
    private void stamp(UUID contactId, SendPlan plan, Timestamp at) {
        if (plan.consentAt() == null) {
            throw new IllegalStateException("A number is only sent to when its uploader confirmed consent");
        }
        jdbc.update("UPDATE contacts SET consent_at = ?, consent_source = ?, updated_at = ? "
                + "WHERE id = ? AND consent_at IS NULL AND opted_out_at IS NULL",
                Timestamp.from(plan.consentAt()), plan.consentSource(), at, contactId);
    }

    /** Gives the upload to a draft. Refused when another draft holds it. */
    public void attach(UUID uploadId, UUID broadcastId) {
        int n = jdbc.update("UPDATE broadcast_upload SET broadcast_id = ? WHERE id = ? AND (broadcast_id IS NULL OR broadcast_id = ?)",
                broadcastId, uploadId, broadcastId);
        if (n == 0) {
            if (!exists(uploadId)) {
                throw ApiException.notFound();
            }
            throw ApiException.conflict("upload_in_use", "This list is already used by another broadcast");
        }
    }

    /** Takes the upload back from a draft; the rows stay, and the upload is purged after 24 hours unless a draft takes it again */
    public void detach(UUID broadcastId) {
        jdbc.update("UPDATE broadcast_upload SET broadcast_id = NULL WHERE broadcast_id = ?", broadcastId);
    }

    /** How many columns the upload's file has: the column numbers a broadcast may use (plan 26, phase 5) */
    public int columnCount(UUID uploadId) {
        return columnNames(uploadId).size();
    }

    /** The file's column names, in column order */
    public List<String> columnNames(UUID uploadId) {
        return load(uploadId).columns();
    }

    public boolean exists(UUID uploadId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM broadcast_upload WHERE id = ?", Integer.class, uploadId);
        return n != null && n > 0;
    }

    /** The counts by state the screen shows, read from contacts now */
    public Map<String, Object> counts(UUID uploadId, boolean marketing) {
        @SuppressWarnings("unchecked")
        Map<String, Object> counts = (Map<String, Object>) view(uploadId, marketing).get("counts");
        return counts;
    }

    // ---- Reading and writing the stored upload ----

    /** The upload's own record, as stored */
    private record Stored(UUID id, String fileName, String sheetName, List<String> columns, boolean hasHeader,
                          Integer phoneColumn, Integer nameColumn, UUID branchId, Instant confirmedAt, String consentSource,
                          boolean attached) {
        boolean confirmed() {
            return confirmedAt != null;
        }
    }

    private Stored load(UUID id) {
        List<Stored> found = jdbc.query("SELECT id, file_name, sheet_name, columns::text AS columns, has_header, phone_column, "
                        + "name_column, branch_id, consent_confirmed_at, consent_source, broadcast_id FROM broadcast_upload WHERE id = ?",
                (rs, i) -> new Stored(rs.getObject("id", UUID.class), rs.getString("file_name"), rs.getString("sheet_name"),
                        headersOf(rs.getString("columns")), rs.getBoolean("has_header"),
                        (Integer) rs.getObject("phone_column"), (Integer) rs.getObject("name_column"),
                        rs.getObject("branch_id", UUID.class),
                        rs.getTimestamp("consent_confirmed_at") == null ? null : rs.getTimestamp("consent_confirmed_at").toInstant(),
                        rs.getString("consent_source"), rs.getObject("broadcast_id", UUID.class) != null),
                id);
        if (found.isEmpty()) {
            throw ApiException.notFound();
        }
        return found.get(0);
    }

    private List<UploadRow> rowsOf(UUID id) {
        return jdbc.query("SELECT row_no, raw_phone, phone, name, cells::text AS cells, state, reason "
                        + "FROM broadcast_upload_row WHERE upload_id = ? ORDER BY row_no",
                (rs, i) -> new UploadRow(rs.getInt("row_no"), rs.getString("raw_phone"), rs.getString("phone"),
                        rs.getString("name"), UploadRow.State.valueOf(rs.getString("state")),
                        UploadRow.Reason.valueOf(rs.getString("reason")), cellsOf(rs.getString("cells"))),
                id);
    }

    private void insertRows(UUID uploadId, List<UploadRow> rows) {
        List<Object[]> args = new ArrayList<>(rows.size());
        for (UploadRow r : rows) {
            args.add(new Object[] {uploadId, r.rowNumber(), r.rawPhone(), r.phone(), r.name(),
                    writeJson(r.cells()), r.state().name(), r.reason().name()});
        }
        jdbc.batchUpdate("INSERT INTO broadcast_upload_row (upload_id, row_no, raw_phone, phone, name, cells, state, reason) "
                + "VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?)", args);
    }

    private void deleteUnattached(UUID id) {
        Stored stored = load(id);
        if (stored.attached()) {
            throw ApiException.conflict("upload_in_use", "A draft broadcast uses this list. Remove the draft's list first.");
        }
        jdbc.update("DELETE FROM broadcast_upload WHERE id = ?", id);
    }

    // ---- Views ----

    private Map<String, Object> view(UUID id, boolean marketing) {
        Stored stored = load(id);
        List<Classified> all = classified(id, marketing);
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String state : List.of(READY, NEEDS_CONSENT, OPTED_OUT, RECENTLY_SENT, INVALID, DUPLICATE)) {
            counts.put(state, 0);
        }
        int newNumbers = 0;
        for (Classified c : all) {
            counts.merge(c.shown(), 1, Integer::sum);
            if (c.newNumber()) {
                newNumbers++;
            }
        }
        counts.put("total", all.size());
        // People who have not written to us, whether or not the uploader has confirmed they agreed
        counts.put("newNumbers", newNumbers);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", stored.id());
        out.put("fileName", stored.fileName());
        out.put("sheetName", stored.sheetName());
        out.put("columns", columnViews(stored.columns()));
        out.put("hasHeader", stored.hasHeader());
        out.put("phoneColumn", stored.phoneColumn());
        out.put("nameColumn", stored.nameColumn());
        out.put("branchId", stored.branchId());
        out.put("consentConfirmed", stored.confirmed());
        out.put("consentSource", stored.consentSource());
        out.put("counts", counts);
        out.put("rows", all.stream().limit(PREVIEW_ROWS).map(this::rowView).toList());
        return out;
    }

    private Map<String, Object> rowView(Classified c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rowNumber", c.row().rowNumber());
        m.put("rawPhone", c.row().rawPhone());
        m.put("phone", c.row().phone());
        m.put("name", c.row().name());
        m.put("state", c.shown());
        m.put("reason", c.row().reason().name());
        return m;
    }

    private List<Map<String, String>> columnViews(List<String> headers) {
        List<Map<String, String>> out = new ArrayList<>(headers.size());
        for (int i = 0; i < headers.size(); i++) {
            out.add(Map.of("key", String.valueOf(i), "header", headers.get(i)));
        }
        return out;
    }

    // ---- Helpers ----

    /** Only the branches the caller may use; the upload's contacts and conversations go to that branch */
    private void requireBranch(UserRef caller, UUID branchId) {
        if (branchId == null) {
            throw ApiException.badRequest("branch_required", "Choose the branch these people are from");
        }
        if (!audiences.branchesOf(caller).contains(branchId)) {
            throw ApiException.forbidden("branch_not_yours", "You can only use the branches you work at.");
        }
    }

    private List<String> headersOf(String columnsJson) {
        try {
            List<Map<String, String>> cols = json.readValue(columnsJson, new TypeReference<>() {});
            return cols.stream().map(m -> m.get("header")).toList();
        } catch (Exception e) {
            throw new IllegalStateException("Stored columns are not readable");
        }
    }

    private List<String> cellsOf(String cellsJson) {
        try {
            return json.readValue(cellsJson, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            throw new IllegalStateException("Stored cells are not readable");
        }
    }

    /** The file name without any folder, limited to what the column holds */
    static String fileName(String raw) {
        String name = raw == null ? "" : raw.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).trim();
        if (name.isEmpty()) {
            name = "upload";
        }
        return name.length() > 200 ? name.substring(0, 200) : name;
    }

    /** One CSV field, quoted, with a formula character at its start made harmless */
    static String csvCell(String value) {
        String v = value == null ? "" : value;
        if (!v.isEmpty() && "=+-@\t\r".indexOf(v.charAt(0)) >= 0) {
            v = "'" + v;
        }
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Could not store the upload");
        }
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
