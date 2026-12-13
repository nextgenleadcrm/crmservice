package com.kvs.crm.domain;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Two public endpoints for the domains (docs/plans/25-multi-domain.md, §4.3 and §5.2). Neither returns anything about users.
 */
@RestController
public class DomainController {

    /** The sign-in page's branding. {@code logo} is the logo's address, or null when the tenant has none. */
    public record Branding(String name, String logo, boolean platform) {
    }

    private final DomainDirectory domains;
    private final HostRules rules;
    private final BrandingService branding;
    private final BrandLogoService logos;
    private final String internalHost;

    public DomainController(DomainDirectory domains, HostRules rules, BrandingService branding, BrandLogoService logos,
                            @Value("${crm.domains.internal-host:crmservice:8100}") String internalHost) {
        this.domains = domains;
        this.rules = rules;
        this.branding = branding;
        this.logos = logos;
        this.internalHost = internalHost.trim().toLowerCase();
    }

    /**
     * Caddy's on-demand TLS check: 200 when the name is an ACTIVE domain, 404 otherwise. Answers only to Caddy: the request must
     * carry the internal host (port 8100 is not published, so nothing else can reach this). It sits under /api/v1/auth/ because
     * ms-core's JWT interceptor answers 401 to every other path without a token, and excludes this prefix.
     */
    @GetMapping("/api/v1/auth/tls-allowed")
    public ResponseEntity<Void> tlsAllowed(@RequestParam(value = "domain", required = false) String domain,
                                           HttpServletRequest request) {
        if (!internalHost.equalsIgnoreCase(String.valueOf(request.getHeader("Host")))) {
            return ResponseEntity.notFound().build();
        }
        return domains.tenantFor(domain).isPresent() ? ResponseEntity.ok().build() : ResponseEntity.notFound().build();
    }

    /**
     * What the sign-in page shows before anyone is signed in: the tenant's name for its domain, or the product name on the
     * platform host. Any other host is unknown.
     */
    @GetMapping("/api/v1/auth/branding")
    public ResponseEntity<Branding> branding(HttpServletRequest request) {
        String name = DomainDirectory.normalise(request.getServerName());
        if (name != null && name.equals(rules.platformHost())) {
            return ResponseEntity.ok(new Branding(BrandingService.PRODUCT, null, true));
        }
        return domains.tenantFor(name)
                .map(tenant -> ResponseEntity.ok(new Branding(branding.tenantName(tenant), logoAddress(tenant), false)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** The address of the tenant's logo, with a version so a replaced logo is not served from the browser's cache */
    private String logoAddress(String tenantId) {
        return logos.version(tenantId)
                .map(version -> "/crmservice/api/v1/auth/branding/logo?v=" + version)
                .orElse(null);
    }
}
