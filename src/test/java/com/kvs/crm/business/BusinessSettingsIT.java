package com.kvs.crm.business;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The kind of business and the booking word (docs/plans/40-business-type.md): a hospital with no row, admins only, nothing written on a bad value */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class BusinessSettingsIT {

    static final UserRef REP_RAVI = new UserRef(RAVI, "REP");

    @Autowired BusinessSettings settings;
    @Autowired JdbcTemplate jdbc;

    UserRef admin;

    @BeforeEach
    void reset() {
        clear();
        admin = new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'admin@test'", UUID.class), "ADMIN");
    }

    @AfterEach
    void clear() {
        jdbc.update("DELETE FROM " + SCHEMA + ".tenant_setting WHERE name IN ('business_type', 'booking_word')");
        jdbc.update("DELETE FROM " + SCHEMA + ".settings_audit WHERE area = 'business.profile'");
    }

    private BusinessSettings.Profile profile() {
        return TenantContext.callAs(TENANT, settings::profile);
    }

    @Test
    void anAccountIsAHospitalWithDoctorsUntilAnAdminChooses() {
        assertThat(profile()).isEqualTo(BusinessSettings.Profile.HOSPITAL);
    }

    @Test
    void anAdminSavesTheKindAndTheWordAndTheAuditRecordsIt() {
        TenantContext.runAs(TENANT, () -> settings.set(admin, "shop", "stylist"));
        assertThat(profile()).isEqualTo(new BusinessSettings.Profile(BusinessType.SHOP, "stylist"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".settings_audit WHERE area = 'business.profile'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void aKindAloneKeepsTheWordAndAWordAloneKeepsTheKind() {
        TenantContext.runAs(TENANT, () -> settings.set(admin, "institute", null));
        assertThat(profile()).isEqualTo(new BusinessSettings.Profile(BusinessType.INSTITUTE, "trainer"));
        TenantContext.runAs(TENANT, () -> settings.set(admin, null, "adviser"));
        assertThat(profile()).isEqualTo(new BusinessSettings.Profile(BusinessType.INSTITUTE, "adviser"));
    }

    @Test
    void aKindWithNoWordStartsWithItsOwn() {
        TenantContext.runAs(TENANT, () -> settings.set(admin, "property", null));
        assertThat(profile()).isEqualTo(new BusinessSettings.Profile(BusinessType.PROPERTY, "adviser"));
    }

    @Test
    void aBadValueIsRefusedAndNothingIsWritten() {
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> settings.set(admin, "shop", "guru")))
                .isInstanceOf(ApiException.class).hasMessageContaining("Choose one of the words");
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> settings.set(admin, "bakery", "expert")))
                .isInstanceOf(ApiException.class).hasMessageContaining("kinds of business");
        assertThat(profile()).isEqualTo(BusinessSettings.Profile.HOSPITAL);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".tenant_setting WHERE name IN ('business_type', 'booking_word')", Integer.class))
                .isZero();
    }

    @Test
    void onlyAnAdminChangesIt() {
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> settings.set(REP_RAVI, "shop", null)))
                .isInstanceOf(ApiException.class);
        assertThat(profile()).isEqualTo(BusinessSettings.Profile.HOSPITAL);
    }

    @Test
    void nothingSentIsRefused() {
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> settings.set(admin, null, null)))
                .isInstanceOf(ApiException.class).hasMessageContaining("businessType");
    }
}
