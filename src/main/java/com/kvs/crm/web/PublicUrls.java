package com.kvs.crm.web;

import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.domain.DomainDirectory;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * The public addresses of the service (docs/plans/25-multi-domain.md, §6).
 *
 * <ul>
 *   <li>{@link #appOrigin} is where a person opens the app: the tenant's primary domain, or the platform origin when it has none.
 *       Every link a person follows is built from it.</li>
 *   <li>{@link #webhookOrigin} is the platform origin. Meta and Exotel call it, so it never depends on a client's DNS.</li>
 * </ul>
 */
@Component
public class PublicUrls {

    private final DomainDirectory domains;
    private final ChannelSettings settings;

    public PublicUrls(DomainDirectory domains, ChannelSettings settings) {
        this.domains = domains;
        this.settings = settings;
    }

    /** https://&lt;the tenant's primary domain&gt;, else the platform origin. Null when neither is set. */
    public String appOrigin(String tenantId) {
        Optional<String> primary = domains.primaryDomain(tenantId);
        return primary.map(domain -> "https://" + domain).orElseGet(this::webhookOrigin);
    }

    /** The platform origin (no path, no trailing slash): common.platform_setting, else CRM_PUBLIC_URL. Null when neither is set. */
    public String webhookOrigin() {
        return settings.publicOrigin();
    }
}
