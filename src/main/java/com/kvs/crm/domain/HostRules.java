package com.kvs.crm.domain;

import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.web.PublicUrls;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Optional;

/**
 * Decides whether a request's host may serve the tenant it is for (docs/plans/25-multi-domain.md, §5.4 and §8).
 *
 * <p>Modes ({@code crm.domains.host-check}, env {@code CRM_HOST_CHECK}): {@code off} checks nothing; {@code log} records
 * every mismatch and refuses nothing (production runs this for the first week); {@code enforce} refuses it.</p>
 */
@Slf4j
@Component
public class HostRules {

    public enum Mode { OFF, LOG, ENFORCE }

    /** OK when the host may serve the tenant. WRONG_DOMAIN: the tenant has its own address, given in {@code address}. */
    public enum Verdict { OK, WRONG_DOMAIN, UNKNOWN_HOST }

    public record Check(Verdict verdict, String address) {
    }

    private final DomainDirectory domains;
    private final PublicUrls urls;
    private final ChannelSettings settings;
    private final Mode mode;

    public HostRules(DomainDirectory domains, PublicUrls urls, ChannelSettings settings,
                     @Value("${crm.domains.host-check:off}") String mode) {
        this.domains = domains;
        this.urls = urls;
        this.settings = settings;
        this.mode = Mode.valueOf(mode.trim().toUpperCase());
    }

    public Mode mode() {
        return mode;
    }

    /**
     * The platform host (the host of the platform origin), or null when no origin is set. It is never a tenant domain:
     * the script refuses to add it.
     */
    public String platformHost() {
        String origin = settings.publicOrigin();
        if (origin == null) {
            return null;
        }
        try {
            return DomainDirectory.normalise(URI.create(origin).getHost());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Whether {@code host} may serve {@code tenantId}. A null tenant is never allowed on a tenant domain. */
    public Check check(String host, String tenantId) {
        return check(host, tenantId, false);
    }

    /**
     * As above, for a session of the mobile app when {@code mobile} is true. The app has one address, the platform host, so
     * that host serves it for every tenant, also one with its own domain (docs/plans/32-mobile-app.md, §5.1).
     */
    public Check check(String host, String tenantId, boolean mobile) {
        String name = DomainDirectory.normalise(host);
        if (name == null) {
            return new Check(Verdict.UNKNOWN_HOST, null);
        }
        if (name.equals(platformHost())) {
            if (mobile || tenantId == null || !domains.hasActiveDomain(tenantId)) {
                return new Check(Verdict.OK, null);
            }
            return new Check(Verdict.WRONG_DOMAIN, urls.appOrigin(tenantId));
        }
        Optional<String> owner = domains.tenantFor(name);
        if (owner.isEmpty()) {
            return new Check(Verdict.UNKNOWN_HOST, null);
        }
        if (owner.get().equals(tenantId)) {
            return new Check(Verdict.OK, null);
        }
        // The address is the account's own tenant's, not the owner of this host's: another tenant's name must not be shown
        return new Check(Verdict.WRONG_DOMAIN, urls.appOrigin(tenantId));
    }

    /** The tenant's own web address, or null when its people use the platform host. */
    public String ownAddress(String tenantId) {
        return domains.hasActiveDomain(tenantId) ? urls.appOrigin(tenantId) : null;
    }

    /** Logs a mismatch, and returns true when the request must be refused (mode enforce). */
    public boolean refuses(Check check, String host, String tenantId) {
        if (check.verdict() == Verdict.OK || mode == Mode.OFF) {
            return false;
        }
        if (mode == Mode.LOG) {
            log.warn("Host check: {} for tenant {} on host {} (mode log, not refused)", check.verdict(), tenantId, host);
            return false;
        }
        return true;
    }
}
