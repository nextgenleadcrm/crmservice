package com.kvs.crm.domain;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import com.kvs.crm.web.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.security.Principal;
import java.time.Duration;

/**
 * The sign-in logo: uploaded and removed by an admin (Settings → Your Organization → Brand), and read by the sign-in page on the tenant's
 * own address. The read is public, so it answers only for the tenant that owns the host; it never takes a tenant from the URL.
 */
@RestController
public class BrandLogoController {

    private final BrandLogoService logos;
    private final DomainDirectory domains;
    private final HostRules rules;
    private final CurrentUser currentUser;

    public BrandLogoController(BrandLogoService logos, DomainDirectory domains, HostRules rules, CurrentUser currentUser) {
        this.logos = logos;
        this.domains = domains;
        this.rules = rules;
        this.currentUser = currentUser;
    }

    @PostMapping(value = "/api/v1/auth/brand/logo", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Void> upload(@RequestParam("file") MultipartFile file, Principal principal) {
        UserRef caller = currentUser.require(principal);
        logos.upload(caller, file);
        return ResponseEntity.noContent().build();
    }

    /** The signed-in user's own tenant's logo, for the admin's Brand card. */
    @GetMapping("/api/v1/auth/brand/logo")
    public ResponseEntity<byte[]> ownLogo(Principal principal) {
        currentUser.require(principal);
        String tenantId = TenantContext.current().orElseThrow(ApiException::notFound);
        BrandLogoService.Logo logo = logos.logo(tenantId).orElseThrow(ApiException::notFound);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(logo.contentType()))
                .cacheControl(CacheControl.noCache())
                .header("X-Content-Type-Options", "nosniff")
                .body(logo.bytes());
    }

    @DeleteMapping("/api/v1/auth/brand/logo")
    public ResponseEntity<Void> remove(Principal principal) {
        UserRef caller = currentUser.require(principal);
        logos.remove(caller);
        return ResponseEntity.noContent().build();
    }

    /** The logo for the tenant that owns this address. 404 on the platform host, on an unknown host, or with no logo. */
    @GetMapping("/api/v1/auth/branding/logo")
    public ResponseEntity<byte[]> logo(HttpServletRequest request) {
        String name = DomainDirectory.normalise(request.getServerName());
        if (name == null || name.equals(rules.platformHost())) {
            throw ApiException.notFound();
        }
        String tenantId = domains.tenantFor(name).orElseThrow(ApiException::notFound);
        BrandLogoService.Logo logo = logos.logo(tenantId).orElseThrow(ApiException::notFound);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(logo.contentType()))
                .cacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePublic())
                .header("X-Content-Type-Options", "nosniff")
                .body(logo.bytes());
    }
}
