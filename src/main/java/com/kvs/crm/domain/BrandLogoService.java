package com.kvs.crm.domain;

import com.kvs.core.exception.BadRequestException;
import com.kvs.core.storage.FileType;
import com.kvs.core.storage.FileUploads;
import com.kvs.core.storage.StoredFile;
import com.kvs.core.storage.StoredFiles;
import com.kvs.core.storage.UploadPolicy;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The logo a tenant shows on its own sign-in page (docs/plans/25-multi-domain.md, §5.2, phase 3). The file is the tenant's own
 * data, so it goes to the tenant's file store area, and tenant_setting keeps its key under {@link #SETTING}. Only PNG and JPEG,
 * up to 200 KB: ms-core has no WebP type, and SVG can carry script. The admin uploads and removes it; anyone can read it on
 * the tenant's own address, through {@link BrandLogoController}.
 */
@Service
public class BrandLogoService {

    static final String SETTING = "brand_logo_key";
    static final UploadPolicy POLICY = new UploadPolicy("branding", Set.of(FileType.PNG, FileType.JPEG), 200L * 1024);

    /** The logo bytes and the content type to send them with */
    public record Logo(byte[] bytes, String contentType) {
    }

    private final JdbcTemplate jdbc;
    private final FileUploads files;
    private final LeadAccess access;

    public BrandLogoService(JdbcTemplate jdbc, FileUploads files, LeadAccess access) {
        this.jdbc = jdbc;
        this.files = files;
        this.access = access;
    }

    /** Stores the logo for the caller's tenant, replacing the old one once the new one is saved. */
    @Transactional
    public void upload(UserRef caller, MultipartFile file) {
        access.requireAdmin(caller);
        String tenantId = currentTenant();
        StoredFile stored;
        try {
            stored = files.save(tenantId, POLICY, caller.id(), file);
        } catch (BadRequestException e) {
            // empty, over 200 KB, or not really a PNG or JPEG
            throw ApiException.badRequest("bad_logo", e.getMessage());
        }
        StoredFiles.deleteOnRollback(files.store(), stored.key());
        Optional<String> old = keyNow();
        jdbc.update("INSERT INTO tenant_setting (name, value, updated_by, updated_at) VALUES (?, ?, ?, now()) "
                + "ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, updated_by = EXCLUDED.updated_by, updated_at = now()",
                SETTING, stored.key(), caller.id());
        old.ifPresent(key -> StoredFiles.deleteAfterCommit(files.store(), key));
    }

    /** Removes the tenant's logo. Does nothing when there is none. */
    @Transactional
    public void remove(UserRef caller) {
        access.requireAdmin(caller);
        Optional<String> old = keyNow();
        if (old.isEmpty()) {
            return;
        }
        jdbc.update("DELETE FROM tenant_setting WHERE name = ?", SETTING);
        StoredFiles.deleteAfterCommit(files.store(), old.get());
    }

    /** A short token that changes with the logo, so the browser can cache it and still see a new one. Empty when there is none. */
    public Optional<String> version(String tenantId) {
        return TenantContext.callAs(tenantId, this::keyNow).map(key -> Integer.toHexString(key.hashCode()));
    }

    /** The logo of a tenant, for the public sign-in page. Empty when the tenant has none or the file is gone. */
    public Optional<Logo> logo(String tenantId) {
        return TenantContext.callAs(tenantId, this::keyNow).flatMap(key -> files.store().readAllBytes(key)
                .map(bytes -> new Logo(bytes, contentType(key))));
    }

    /** Must run inside the tenant's context (TenantContext). */
    private Optional<String> keyNow() {
        List<String> rows = jdbc.query("SELECT value FROM tenant_setting WHERE name = ?", (rs, i) -> rs.getString(1), SETTING);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private String currentTenant() {
        return TenantContext.current().orElseThrow(ApiException::notFound);
    }

    private static String contentType(String key) {
        return FileType.fromKey(key).map(FileType::contentType).orElse("application/octet-stream");
    }
}
