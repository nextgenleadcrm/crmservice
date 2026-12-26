package com.kvs.crm.auth.service;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.campaign.upload.PhoneNumbers;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The tenant's branches (docs/plans/10-multiple-numbers.md): a hospital or location of the tenant. An admin creates and
 * renames them. Everyone sees the branches they work at; an admin sees all of them. A branch's address and phone are what
 * the {@code BRANCH_ADDRESS} and {@code BRANCH_PHONE} template variables fill in.
 */
@Service
public class BranchService {

    private static final Pattern CODE = Pattern.compile("^[A-Z0-9_-]{2,20}$");

    /** {@code phone} is in +E.164 form, or null when the branch has none. */
    public record Branch(String id, String code, String name, String address, String phone, boolean active) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final UserAdminService users;

    public BranchService(JdbcTemplate jdbc, LeadAccess access, UserAdminService users) {
        this.jdbc = jdbc;
        this.access = access;
        this.users = users;
    }

    /** The branches the caller works at (an admin: all of them), and for a rep also those of their open leads, which come by number. */
    public List<Branch> list(UserRef caller) {
        Set<UUID> allowed = users.branchesOf(caller);
        String sql = "SELECT id::text AS id, code, name, address, phone, active FROM branch ORDER BY created_at";
        List<Branch> all = jdbc.query(sql, BranchService::row);
        if (allowed == null) {
            return all;
        }
        if (!caller.isManager()) {
            allowed.addAll(jdbc.queryForList("SELECT DISTINCT branch_id FROM deals WHERE assigned_to = ? AND status = 'open'", UUID.class, caller.id()));
        }
        return all.stream().filter(b -> allowed.contains(UUID.fromString(b.id()))).toList();
    }

    public Branch create(UserRef caller, String code, String name, String address, String phone) {
        access.requireAdmin(caller);
        String c = code == null ? "" : code.trim().toUpperCase();
        String n = name == null ? "" : name.trim();
        if (!CODE.matcher(c).matches()) {
            throw ApiException.badRequest("branch_code_invalid", "The branch code is 2 to 20 capitals, digits, '-' or '_'.");
        }
        if (n.isEmpty() || n.length() > 120) {
            throw ApiException.badRequest("branch_name_required", "The branch needs a name, up to 120 characters.");
        }
        String e164 = phoneOrNull(phone);
        if (jdbc.queryForObject("SELECT count(*) FROM branch WHERE code = ?", Integer.class, c) > 0) {
            throw ApiException.conflict("branch_code_taken", "Another branch already has this code.");
        }
        String tenant = com.kvs.core.tenancy.TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        UUID id = jdbc.queryForObject("INSERT INTO branch (tenant_id, code, name, address, phone) VALUES (?, ?, ?, ?, ?) RETURNING id",
                UUID.class, tenant, c, n, blankToNull(address), e164);
        return get(id);
    }

    /**
     * Renames a branch, changes its address or phone, or deactivates it. Its code doesn't change. A null address or phone
     * keeps the saved one; a blank one clears it.
     */
    public Branch update(UserRef caller, UUID id, String name, String address, String phone, Boolean active) {
        access.requireAdmin(caller);
        Branch current = get(id);
        String n = name == null ? current.name() : name.trim();
        if (n.isEmpty() || n.length() > 120) {
            throw ApiException.badRequest("branch_name_required", "The branch needs a name, up to 120 characters.");
        }
        String e164 = phone == null ? current.phone() : phoneOrNull(phone);
        jdbc.update("UPDATE branch SET name = ?, address = ?, phone = ?, active = ? WHERE id = ?",
                n, address == null ? current.address() : blankToNull(address), e164,
                active == null ? current.active() : active, id);
        return get(id);
    }

    private Branch get(UUID id) {
        List<Branch> rows = jdbc.query("SELECT id::text AS id, code, name, address, phone, active FROM branch WHERE id = ?",
                BranchService::row, id);
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        return rows.get(0);
    }

    /**
     * The branch's values for the template variables BRANCH_ADDRESS and BRANCH_PHONE, read from the saved branch. A blank
     * value is left out, so the variable takes its default text. Used by every send path, which passes the lead's branch.
     */
    public static Map<String, String> templateValues(JdbcTemplate jdbc, UUID branchId) {
        Map<String, String> out = new HashMap<>();
        if (branchId == null) {
            return out;
        }
        for (Map<String, Object> row : jdbc.queryForList("SELECT address, phone FROM branch WHERE id = ?", branchId)) {
            putIfPresent(out, "BRANCH_ADDRESS", row.get("address"));
            putIfPresent(out, "BRANCH_PHONE", row.get("phone"));
        }
        return out;
    }

    private static void putIfPresent(Map<String, String> out, String key, Object value) {
        if (value != null && !value.toString().isBlank()) {
            out.put(key, value.toString());
        }
    }

    private static Branch row(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Branch(rs.getString("id"), rs.getString("code"), rs.getString("name"),
                rs.getString("address"), rs.getString("phone"), rs.getBoolean("active"));
    }

    /** The number in +E.164 form, or null when none was given. A number that isn't one is refused. */
    private static String phoneOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        PhoneNumbers.Result result = PhoneNumbers.normalize(raw.trim());
        if (!result.valid()) {
            throw ApiException.badRequest("branch_phone_invalid",
                    "The branch phone needs the country code, for example +91 98765 43210.");
        }
        return result.e164();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
