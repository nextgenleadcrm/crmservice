package com.kvs.crm.auth.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.mobile.MobileSessions;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.LeadTakers;
import com.kvs.crm.routing.service.ManualAssignService;
import com.kvs.crm.routing.service.NumberTeam;
import com.kvs.crm.web.ApiException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Adding users, temporary passwords, resets, deactivation. Passwords are stored only as BCrypt hashes and never returned
 * except once, as the temporary password a manager hands over; nothing logs one. Plan 12.
 */
@Service
public class UserAdminService {

    public static final int MIN_PASSWORD_LENGTH = 10;
    /** A temporary password works this long, and the user must then choose their own */
    public static final Duration TEMP_PASSWORD_LIFETIME = Duration.ofHours(72);

    /** Without look-alikes: no i, l, o, 0 or 1 */
    private static final String TEMP_ALPHABET = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final int TEMP_LENGTH = 12;
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A new user and their temporary password, shown once */
    public record NewUser(UUID userId, String temporaryPassword) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final Clock clock;
    private final MobileSessions mobileSessions;
    private final NumberTeam numbers;
    private final LeadTakers takers;
    private final ManualAssignService manualAssign;
    private final PasswordEncoder encoder = new BCryptPasswordEncoder();

    public UserAdminService(JdbcTemplate jdbc, LeadAccess access, Clock clock, MobileSessions mobileSessions, NumberTeam numbers,
                            LeadTakers takers, ManualAssignService manualAssign) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
        this.mobileSessions = mobileSessions;
        this.numbers = numbers;
        this.takers = takers;
        this.manualAssign = manualAssign;
    }

    /**
     * Adds a user with a temporary password. A manager adds reps, who work at the manager's own branches. An admin adds reps,
     * managers and admins. Without branches, a rep or manager works at the tenant's first branch; an admin has none.
     */
    @Transactional
    public NewUser addUser(UserRef caller, String name, String email, String phone, String role,
                           int maxActiveLeads, int maxNewPerHour, String weight, List<UUID> branchIds) {
        return addUser(caller, name, email, phone, role, maxActiveLeads, maxNewPerHour, weight, branchIds, null);
    }

    /** As above, with the numbers a new rep answers (docs/plans/35-number-routing.md). Ignored for a manager or an admin. */
    @Transactional
    public NewUser addUser(UserRef caller, String name, String email, String phone, String role, int maxActiveLeads,
                           int maxNewPerHour, String weight, List<UUID> branchIds, List<String> entryNumbers) {
        return addUser(caller, name, email, phone, role, maxActiveLeads, maxNewPerHour, weight, branchIds, entryNumbers, null);
    }

    /**
     * As above. When the account had one person who took every lead (LeadTakers.soloAdmin), a new rep asks that admin's answer:
     * keepTakingLeads true (also when left out, or when a manager adds the rep) keeps them in the pool beside the rep, false gives
     * the leads to the rep alone (docs/plans/43-single-admin.md, decision 2). A new admin keeps the first one in the pool too (§5).
     */
    @Transactional
    public NewUser addUser(UserRef caller, String name, String email, String phone, String role, int maxActiveLeads,
                           int maxNewPerHour, String weight, List<UUID> branchIds, List<String> entryNumbers, Boolean keepTakingLeads) {
        access.requireManager(caller);
        requireText(name, "name_required", "Name is required");
        requireText(email, "email_required", "Email is required");
        String wanted = role == null || role.isBlank() ? "REP" : role.trim().toUpperCase();
        if (!List.of("REP", "MANAGER", "ADMIN").contains(wanted)) {
            throw ApiException.badRequest("role_invalid", "The role must be REP, MANAGER or ADMIN");
        }
        if (!caller.isAdmin() && !"REP".equals(wanted)) {
            throw ApiException.forbidden("reps_only_for_managers", "A manager can add reps only");
        }
        String tenant = tenant();
        // Read before the new user is added: who took every lead until now
        Optional<UUID> soloBefore = takers.soloAdmin();
        String temp = temporaryPassword();
        UUID id;
        try {
            id = jdbc.queryForObject(
                    "INSERT INTO common.users (tenant_id, name, email, phone_e164, password_hash, role, active, "
                            + "must_change_password, temp_password_expires_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, true, true, ?) RETURNING id",
                    UUID.class, tenant, name.trim(), email.trim().toLowerCase(), blankToNull(phone),
                    encoder.encode(temp), wanted, expiry());
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("duplicate_user", "A user with this email or phone already exists");
        }
        if ("REP".equals(wanted)) {
            jdbc.update("INSERT INTO rep_profile (user_id, tenant_id, max_active_leads, max_new_per_hour, weight, status) "
                            + "VALUES (?, ?, ?, ?, ?::numeric, 'OFFLINE')",
                    id, tenant, maxActiveLeads, maxNewPerHour, weight == null ? "1.00" : weight);
            numbers.replace(id, entryNumbers);
        }
        // A one-person account gets its first rep, or a second admin: the person who had every lead keeps them, unless an admin
        // says the rep takes them alone (decision 2). A manager's rep always keeps them in.
        if (soloBefore.isPresent()) {
            if ("REP".equals(wanted)) {
                boolean keep = !caller.isAdmin() || keepTakingLeads == null || keepTakingLeads;
                setAdminSwitch(tenant, soloBefore.get(), keep);
            } else if ("ADMIN".equals(wanted)) {
                setAdminSwitch(tenant, soloBefore.get(), true);
            }
        }
        if (!"ADMIN".equals(wanted)) {
            writeBranches(caller, id, branchIds);
        }
        audit(tenant, caller.id(), id, "CREATED");
        return new NewUser(id, temp);
    }

    /**
     * Gives a user a new temporary password, for a forgotten one, and signs them out everywhere: the old password and every
     * session stop working at once. Returns the temporary password, shown once.
     */
    @Transactional
    public String resetPassword(UserRef caller, UUID userId) {
        access.requireManager(caller);
        requireMayManage(caller, userId);
        String temp = temporaryPassword();
        jdbc.update("UPDATE common.users SET password_hash = ?, must_change_password = true, temp_password_expires_at = ?, "
                + "token_version = token_version + 1 WHERE id = ?", encoder.encode(temp), expiry(), userId);
        mobileSessions.endAll(tenant(), userId, null);
        audit(tenant(), caller.id(), userId, "RESET");
        return temp;
    }

    /**
     * Deactivates or reactivates a rep or manager. Deactivating ends their sessions at once. A rep who still owns open
     * leads cannot be deactivated until those leads are moved to someone else.
     */
    @Transactional
    public void setActive(UserRef caller, UUID userId, boolean active) {
        setActive(caller, userId, active, false);
    }

    /**
     * As above. With moveLeadsToMe, an admin who deactivates a rep with open leads takes those leads: the rep is deactivated first,
     * so the admin may be the only one who takes leads now (docs/plans/43-single-admin.md, §5). The caller must take leads then.
     */
    @Transactional
    public void setActive(UserRef caller, UUID userId, boolean active, boolean moveLeadsToMe) {
        access.requireManager(caller);
        requireMayManage(caller, userId);
        List<UUID> open = List.of();
        if (!active) {
            open = jdbc.queryForList("SELECT id FROM deals WHERE assigned_to = ? AND status = 'open'", UUID.class, userId);
            if (!open.isEmpty() && !moveLeadsToMe) {
                throw ApiException.conflict("has_open_leads", "Move their " + open.size() + " open leads to someone else first");
            }
        }
        jdbc.update("UPDATE common.users SET active = ?, token_version = token_version + 1 WHERE id = ?", active, userId);
        mobileSessions.endAll(tenant(), userId, null);
        audit(tenant(), caller.id(), userId, active ? "REACTIVATED" : "DEACTIVATED");
        if (!open.isEmpty()) {
            if (!caller.isAdmin() || !takers.takesLeads(caller.id())) {
                throw ApiException.conflict("not_a_lead_taker", "Only an admin who takes leads can take their open leads");
            }
            Instant now = clock.instant();
            for (UUID dealId : open) {
                manualAssign.reassign(caller, dealId, caller.id(), "Moved when the rep was deactivated", now);
            }
        }
    }

    /** Turns an admin's "I also take leads" on or off, for the admin who had every lead or the new admin's first (see addUser) */
    private void setAdminSwitch(String tenant, UUID admin, boolean on) {
        if (on) {
            // The flag is set in the insert too: ON CONFLICT alone would leave a new row at the column default (false)
            jdbc.update("INSERT INTO rep_profile (user_id, tenant_id, status, admin_takes_leads) VALUES (?, ?, 'OFFLINE', true) "
                    + "ON CONFLICT (user_id) DO UPDATE SET admin_takes_leads = true", admin, tenant);
        } else {
            jdbc.update("UPDATE rep_profile SET admin_takes_leads = false WHERE user_id = ?", admin);
        }
    }

    /**
     * Replaces the branches a rep or manager works at. Empty or null means the tenant's first branch. A manager can only
     * give the branches they work at; an admin can give any branch of the tenant.
     */
    @Transactional
    public void setBranches(UserRef caller, UUID userId, List<UUID> branchIds) {
        access.requireManager(caller);
        requireMayManage(caller, userId);
        writeBranches(caller, userId, branchIds);
    }

    /**
     * Replaces the numbers a rep answers (docs/plans/35-number-routing.md). None is allowed: the rep then gets leads only from the
     * numbers that are open to every rep. A manager may choose any number of the tenant, for the reps they may change.
     */
    @Transactional
    public void setNumbers(UserRef caller, UUID userId, List<String> entryNumbers) {
        access.requireManager(caller);
        requireMayManage(caller, userId);
        if (!"REP".equals(jdbc.queryForObject("SELECT role FROM common.users WHERE id = ?", String.class, userId))) {
            throw ApiException.badRequest("not_a_rep", "Only a rep answers numbers");
        }
        numbers.replace(userId, entryNumbers);
    }

    /**
     * Changes a rep's or manager's name and phone (the same people as reset and deactivate; see requireMayManage). The email
     * is the sign-in name and is not changed here. A blank phone clears it.
     */
    @Transactional
    public void updateDetails(UserRef caller, UUID userId, String name, String phone) {
        access.requireManager(caller);
        requireMayManage(caller, userId);
        requireText(name, "name_required", "Name is required");
        try {
            jdbc.update("UPDATE common.users SET name = ?, phone_e164 = ? WHERE id = ?", name.trim(), blankToNull(phone), userId);
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("duplicate_phone", "Another user already has this phone number");
        }
        audit(tenant(), caller.id(), userId, "DETAILS_CHANGED");
    }

    /** As setBranches, without the check on the user: a user being added has no branch yet. */
    private void writeBranches(UserRef caller, UUID userId, List<UUID> branchIds) {
        Set<UUID> allowed = branchesOf(caller);
        List<UUID> wanted;
        if (branchIds != null && !branchIds.isEmpty()) {
            wanted = List.copyOf(new java.util.LinkedHashSet<>(branchIds));
        } else if (allowed != null) {
            // A manager's rep goes to the manager's own first branch
            wanted = allowed.stream().sorted().limit(1).toList();
        } else {
            wanted = jdbc.queryForList("SELECT id FROM branch ORDER BY created_at LIMIT 1", UUID.class);
        }
        if (wanted.isEmpty()) {
            throw ApiException.badRequest("no_branch", "Create a branch before you add a rep.");
        }
        for (UUID branch : wanted) {
            Integer exists = jdbc.queryForObject("SELECT count(*) FROM branch WHERE id = ? AND active", Integer.class, branch);
            if (exists == null || exists == 0) {
                throw ApiException.badRequest("branch_not_found", "That branch doesn't exist, or it is not active.");
            }
            if (allowed != null && !allowed.contains(branch)) {
                throw ApiException.forbidden("branch_not_yours", "You can only give branches you work at yourself.");
            }
        }
        String tenant = tenant();
        jdbc.update("DELETE FROM user_branch WHERE user_id = ?", userId);
        for (UUID branch : wanted) {
            jdbc.update("INSERT INTO user_branch (user_id, branch_id, tenant_id) VALUES (?, ?, ?)", userId, branch, tenant);
        }
    }

    /** The branches the caller works at, or null for an admin, who sees every branch. */
    public Set<UUID> branchesOf(UserRef caller) {
        if ("ADMIN".equals(caller.role())) {
            return null;
        }
        return new java.util.HashSet<>(jdbc.queryForList("SELECT branch_id FROM user_branch WHERE user_id = ?", UUID.class, caller.id()));
    }

    /**
     * A user changes their own password. The current one must be right; a temporary one counts. The new one may not be the
     * same. Every other session ends, and the caller gets a fresh token from the password endpoint.
     */
    @Transactional
    public void changeOwnPassword(UserRef caller, String currentPassword, String newPassword) {
        changeOwnPassword(caller, currentPassword, newPassword, null);
    }

    /** As above, from the mobile app: the phone's own session stays. MobileAuthService then gives it a new pair of tokens. */
    @Transactional
    public void changeOwnPassword(UserRef caller, String currentPassword, String newPassword, UUID mobileSession) {
        String hash = jdbc.queryForObject("SELECT password_hash FROM common.users WHERE id = ?", String.class, caller.id());
        if (currentPassword == null || !encoder.matches(currentPassword, hash)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid_credentials", "The current password is not right");
        }
        requirePassword(newPassword);
        if (encoder.matches(newPassword, hash)) {
            throw ApiException.badRequest("same_password", "Choose a password different from the current one");
        }
        jdbc.update("UPDATE common.users SET password_hash = ?, must_change_password = false, temp_password_expires_at = NULL, "
                + "token_version = token_version + 1 WHERE id = ?", encoder.encode(newPassword), caller.id());
        mobileSessions.endAll(tenant(), caller.id(), mobileSession);
        audit(tenant(), caller.id(), caller.id(), "PASSWORD_CHANGED");
    }

    /**
     * Who the caller may reset, re-branch or deactivate. Nobody does their own here (the Me page asks for the current password).
     * An admin's account is not changed here. An admin may change any rep or manager of the tenant. A manager may change only
     * reps who work at a branch the manager works at. A user of another tenant counts as not found.
     */
    private void requireMayManage(UserRef caller, UUID target) {
        if (caller.id().equals(target)) {
            throw ApiException.forbidden("use_own_password", "Change your own password on the Me page");
        }
        List<String> roles = jdbc.queryForList("SELECT role FROM common.users WHERE id = ? AND tenant_id = ?", String.class, target, tenant());
        if (roles.isEmpty()) {
            throw ApiException.notFound();
        }
        String role = roles.get(0);
        if ("ADMIN".equals(role)) {
            throw ApiException.forbidden("admin_account", "An admin's account is not changed from here");
        }
        if (caller.isAdmin()) {
            return;
        }
        if (!"REP".equals(role)) {
            throw ApiException.forbidden("reps_only", "A manager can change only reps");
        }
        Set<UUID> allowed = branchesOf(caller);
        List<UUID> theirs = jdbc.queryForList("SELECT branch_id FROM user_branch WHERE user_id = ?", UUID.class, target);
        if (theirs.stream().noneMatch(allowed::contains)) {
            throw ApiException.forbidden("not_your_rep", "That rep does not work at a branch you work at");
        }
    }

    private void audit(String tenant, UUID actor, UUID target, String action) {
        // The tenant's own log (its schema, by the tenant in context; docs/plans/18-second-tenant.md, S6)
        jdbc.update("INSERT INTO user_audit (tenant_id, actor_id, target_id, action) VALUES (?, ?, ?, ?)",
                tenant, actor, target, action);
    }

    private Timestamp expiry() {
        return Timestamp.from(clock.instant().plus(TEMP_PASSWORD_LIFETIME));
    }

    static void requirePassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw ApiException.badRequest("weak_password",
                    "The password must be at least " + MIN_PASSWORD_LENGTH + " characters");
        }
    }

    static String temporaryPassword() {
        StringBuilder sb = new StringBuilder(TEMP_LENGTH);
        for (int i = 0; i < TEMP_LENGTH; i++) {
            sb.append(TEMP_ALPHABET.charAt(RANDOM.nextInt(TEMP_ALPHABET.length())));
        }
        return sb.toString();
    }

    private static void requireText(String value, String code, String message) {
        if (value == null || value.isBlank()) {
            throw ApiException.badRequest(code, message);
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
