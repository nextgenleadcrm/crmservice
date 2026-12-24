package com.kvs.crm.ai.knowledge;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The agent's documents: opening hours, fees, departments. Admins write them and managers read them. */
@Service
public class KnowledgeService {

    static final int MAX_DOCS = 200;
    static final int MAX_TITLE = 200;
    static final int MAX_CONTENT = 50_000;

    public record DocLine(UUID id, String title, UUID branchId, String branchName, int characters, Instant updatedAt, String updatedBy) {
    }

    public record Doc(UUID id, String title, String content, UUID branchId) {
    }

    /** {@code branchId} null = every branch */
    public record SaveRequest(String title, String content, UUID branchId) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final Clock clock;

    public KnowledgeService(JdbcTemplate jdbc, LeadAccess access, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
    }

    public List<DocLine> list(UserRef caller) {
        access.requireManager(caller);
        return jdbc.query("SELECT k.id, k.title, k.branch_id, b.name AS branch, char_length(k.content) AS characters, k.updated_at, u.name AS who "
                        + "FROM ai_knowledge_doc k LEFT JOIN branch b ON b.id = k.branch_id "
                        + "LEFT JOIN common.users u ON u.id = k.updated_by AND u.tenant_id = k.tenant_id ORDER BY k.title, k.id",
                (rs, i) -> new DocLine(rs.getObject("id", UUID.class), rs.getString("title"), rs.getObject("branch_id", UUID.class),
                        rs.getString("branch"), rs.getInt("characters"), rs.getTimestamp("updated_at").toInstant(), rs.getString("who")));
    }

    public Doc get(UserRef caller, UUID id) {
        access.requireManager(caller);
        return jdbc.query("SELECT id, title, content, branch_id FROM ai_knowledge_doc WHERE id = ?",
                (rs, i) -> new Doc(rs.getObject("id", UUID.class), rs.getString("title"), rs.getString("content"), rs.getObject("branch_id", UUID.class)), id)
                .stream().findFirst().orElseThrow(ApiException::notFound);
    }

    @Transactional
    public Doc add(UserRef caller, SaveRequest request) {
        access.requireAdmin(caller);
        SaveRequest doc = checked(request);
        checkBranch(doc.branchId());
        if (jdbc.queryForObject("SELECT count(*) FROM ai_knowledge_doc", Integer.class) >= MAX_DOCS) {
            throw ApiException.conflict("too_many_documents", "You can have " + MAX_DOCS + " documents. Delete one first.");
        }
        Timestamp now = Timestamp.from(clock.instant());
        UUID id = jdbc.queryForObject("INSERT INTO ai_knowledge_doc (tenant_id, branch_id, title, content, created_by, created_at, updated_by, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id", UUID.class,
                TenantContext.current().orElseThrow(), doc.branchId(), doc.title(), doc.content(), caller.id(), now, caller.id(), now);
        chunk(id, doc);
        audit(caller, "knowledge_added");
        return new Doc(id, doc.title(), doc.content(), doc.branchId());
    }

    @Transactional
    public Doc change(UserRef caller, UUID id, SaveRequest request) {
        access.requireAdmin(caller);
        SaveRequest doc = checked(request);
        // A document of a branch that was closed since can still be corrected
        if (doc.branchId() != null && !doc.branchId().equals(get(caller, id).branchId())) {
            checkBranch(doc.branchId());
        }
        // The row stays locked until the end, so two saves can't mix their pieces
        if (jdbc.update("UPDATE ai_knowledge_doc SET branch_id = ?, title = ?, content = ?, updated_by = ?, updated_at = ? WHERE id = ?",
                doc.branchId(), doc.title(), doc.content(), caller.id(), Timestamp.from(clock.instant()), id) == 0) {
            throw ApiException.notFound();
        }
        jdbc.update("DELETE FROM ai_knowledge_chunk WHERE doc_id = ?", id);
        chunk(id, doc);
        audit(caller, "knowledge_changed");
        return new Doc(id, doc.title(), doc.content(), doc.branchId());
    }

    @Transactional
    public void delete(UserRef caller, UUID id) {
        access.requireAdmin(caller);
        if (jdbc.update("DELETE FROM ai_knowledge_doc WHERE id = ?", id) == 0) {
            throw ApiException.notFound();
        }
        audit(caller, "knowledge_deleted");
    }

    private void chunk(UUID id, SaveRequest doc) {
        List<String> pieces = Chunker.chunks(doc.content());
        for (int i = 0; i < pieces.size(); i++) {
            jdbc.update("INSERT INTO ai_knowledge_chunk (doc_id, branch_id, chunk_index, content) VALUES (?, ?, ?, ?)",
                    id, doc.branchId(), i, doc.title() + "\n" + pieces.get(i));
        }
    }

    private static SaveRequest checked(SaveRequest request) {
        return new SaveRequest(text(request.title(), MAX_TITLE, "bad_title", "The title").replaceAll("\\s+", " "),
                text(request.content(), MAX_CONTENT, "bad_content", "The text"), request.branchId());
    }

    private static String text(String typed, int max, String code, String what) {
        // Postgres can't store the character U+0000, which some copied texts have
        String text = typed == null ? "" : SearchWords.normal(typed.replace("\u0000", "")).strip();
        if (text.isEmpty() || text.codePointCount(0, text.length()) > max) {
            throw ApiException.badRequest(code, what + " needs 1 to " + max + " characters.");
        }
        return text;
    }

    private void checkBranch(UUID branchId) {
        if (branchId != null && jdbc.queryForObject("SELECT count(*) FROM branch WHERE id = ? AND active", Integer.class, branchId) == 0) {
            throw ApiException.badRequest("unknown_branch", "Choose one of your branches.");
        }
    }

    private void audit(UserRef caller, String action) {
        jdbc.update("INSERT INTO settings_audit (area, action, outcome, changed_by) VALUES ('ai', ?, 'ok', ?)", action, caller.id());
    }
}
