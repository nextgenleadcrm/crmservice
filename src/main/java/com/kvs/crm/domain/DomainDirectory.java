package com.kvs.crm.domain;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Which tenant each web address belongs to: the ACTIVE rows of common.tenant_domain, held in memory (docs/plans/25-multi-domain.md,
 * §5.1). Reloaded every {@code crm.domains.refresh-seconds} (30 by default). A host it does not know is read once more from the
 * table, but at most once every {@value #MISS_RELOAD_SECONDS} seconds, so a domain added a moment ago works at once and a flood of
 * unknown names can't flood the database.
 */
@Slf4j
@Component
public class DomainDirectory {

    static final long MISS_RELOAD_SECONDS = 5;

    /** One consistent view: every field is read from the same load */
    private record Snapshot(Map<String, String> tenantByDomain, Map<String, String> primaryByTenant) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private volatile Snapshot snapshot = new Snapshot(Map.of(), Map.of());
    private volatile Instant loadedAt = Instant.EPOCH;

    public DomainDirectory(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** The tenant an ACTIVE domain belongs to. The host is normalised first (see {@link #normalise}). */
    public Optional<String> tenantFor(String host) {
        String name = normalise(host);
        if (name == null) {
            return Optional.empty();
        }
        String tenant = snapshot.tenantByDomain().get(name);
        if (tenant == null && clock.instant().isAfter(loadedAt.plus(Duration.ofSeconds(MISS_RELOAD_SECONDS)))) {
            refresh();
            tenant = snapshot.tenantByDomain().get(name);
        }
        return Optional.ofNullable(tenant);
    }

    /** The tenant's primary ACTIVE domain, or empty when it has none */
    public Optional<String> primaryDomain(String tenantId) {
        return Optional.ofNullable(snapshot.primaryByTenant().get(tenantId));
    }

    /** Whether the tenant has at least one ACTIVE domain. Used to decide whether the platform host may serve it. */
    public boolean hasActiveDomain(String tenantId) {
        return snapshot.primaryByTenant().containsKey(tenantId) || snapshot.tenantByDomain().containsValue(tenantId);
    }

    @Scheduled(fixedDelayString = "${crm.domains.refresh-seconds:30}000", initialDelayString = "${crm.domains.refresh-seconds:30}000")
    public synchronized void refresh() {
        Map<String, String> byDomain = new HashMap<>();
        Map<String, String> primary = new HashMap<>();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT domain, tenant_id, is_primary FROM common.tenant_domain WHERE status = 'ACTIVE'");
        for (Map<String, Object> row : rows) {
            String domain = (String) row.get("domain");
            String tenant = (String) row.get("tenant_id");
            byDomain.put(domain, tenant);
            if (Boolean.TRUE.equals(row.get("is_primary"))) {
                primary.put(tenant, domain);
            }
        }
        snapshot = new Snapshot(Map.copyOf(byDomain), Map.copyOf(primary));
        loadedAt = clock.instant();
        log.debug("Tenant domains loaded: {}", byDomain.size());
    }

    /**
     * A host as a browser or Caddy sends it, reduced to what the table holds: lower case, no port, no trailing dot. Null for
     * a missing or blank host. IP addresses are returned as they are, and never match a row.
     */
    public static String normalise(String host) {
        if (host == null || host.isBlank()) {
            return null;
        }
        String name = host.trim().toLowerCase();
        if (name.startsWith("[")) {
            int close = name.indexOf(']');
            return close < 0 ? null : name.substring(0, close + 1);
        }
        int colon = name.indexOf(':');
        if (colon >= 0) {
            name = name.substring(0, colon);
        }
        while (name.endsWith(".")) {
            name = name.substring(0, name.length() - 1);
        }
        return name.isEmpty() ? null : name;
    }
}
