package com.kvs.crm.auth;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.BranchService;
import com.kvs.crm.auth.service.BranchService.Branch;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;

import static com.kvs.crm.routing.RoutingFixtures.MAIN_BRANCH;
import static com.kvs.crm.routing.RoutingFixtures.MANAGER;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A branch's address and phone (saved in Settings, filled into BRANCH_ADDRESS and BRANCH_PHONE in templates). */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class BranchPhoneIT {

    @Autowired BranchService branches;
    @Autowired JdbcTemplate jdbc;

    private final UserRef admin = new UserRef(MANAGER, "ADMIN");

    @AfterEach
    void clearMainBranch() {
        TenantContext.runAs(TENANT, () -> jdbc.update("UPDATE branch SET address = NULL, phone = NULL WHERE id = ?", MAIN_BRANCH));
    }

    @Test
    void phoneIsSavedInE164AndReadBack() {
        Branch saved = TenantContext.callAs(TENANT,
                () -> branches.update(admin, MAIN_BRANCH, null, "12 MG Road", "98765 43210", null));
        assertThat(saved.phone()).isEqualTo("+919876543210");
        assertThat(saved.address()).isEqualTo("12 MG Road");
        Branch read = TenantContext.callAs(TENANT, () -> branches.list(admin)).stream()
                .filter(b -> b.id().equals(MAIN_BRANCH.toString())).findFirst().orElseThrow();
        assertThat(read.phone()).isEqualTo("+919876543210");
    }

    @Test
    void aNumberThatIsNotOneIsRefused() {
        assertThatThrownBy(() -> TenantContext.callAs(TENANT,
                () -> branches.update(admin, MAIN_BRANCH, null, null, "12", null)))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void nullKeepsTheSavedPhoneAndBlankClearsIt() {
        TenantContext.runAs(TENANT, () -> branches.update(admin, MAIN_BRANCH, null, null, "+919876543210", null));
        Branch kept = TenantContext.callAs(TENANT, () -> branches.update(admin, MAIN_BRANCH, null, null, null, null));
        assertThat(kept.phone()).isEqualTo("+919876543210");
        Branch cleared = TenantContext.callAs(TENANT, () -> branches.update(admin, MAIN_BRANCH, null, null, "  ", null));
        assertThat(cleared.phone()).isNull();
    }

    @Test
    void templateValuesCarryTheBranchAddressAndPhone() {
        TenantContext.runAs(TENANT, () -> branches.update(admin, MAIN_BRANCH, null, "12 MG Road", "+919876543210", null));
        Map<String, String> values = TenantContext.callAs(TENANT, () -> BranchService.templateValues(jdbc, MAIN_BRANCH));
        assertThat(values).containsEntry("BRANCH_ADDRESS", "12 MG Road").containsEntry("BRANCH_PHONE", "+919876543210");
    }

    @Test
    void aBlankBranchValueIsLeftOutSoTheDefaultTextFills() {
        Map<String, String> values = TenantContext.callAs(TENANT, () -> BranchService.templateValues(jdbc, MAIN_BRANCH));
        assertThat(values).doesNotContainKeys("BRANCH_ADDRESS", "BRANCH_PHONE");
        assertThat(BranchService.templateValues(jdbc, null)).isEmpty();
    }
}
