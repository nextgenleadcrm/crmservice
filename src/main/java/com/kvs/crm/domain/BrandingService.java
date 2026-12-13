package com.kvs.crm.domain;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** The public name of a tenant (its display name) and the product name, for the sign-in page */
@Service
public class BrandingService {

    public static final String PRODUCT = "Lead Desk";

    private final JdbcTemplate jdbc;

    public BrandingService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The tenant's display name, or the product name when the tenant has none */
    public String tenantName(String tenantId) {
        return jdbc.query("SELECT display_name FROM common.tenant_schemas WHERE tenant_id = ?",
                        (rs, i) -> rs.getString("display_name"), tenantId)
                .stream().filter(name -> name != null && !name.isBlank()).findFirst().orElse(PRODUCT);
    }
}
