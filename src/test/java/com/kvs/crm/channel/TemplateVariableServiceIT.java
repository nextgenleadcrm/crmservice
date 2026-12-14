package com.kvs.crm.channel;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.TemplateVariableService;
import com.kvs.crm.channel.service.TemplateVariableService.CreateBody;
import com.kvs.crm.channel.service.TemplateVariableService.Setting;
import com.kvs.crm.channel.service.TemplateVariableService.UpdateBody;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static com.kvs.crm.routing.RoutingFixtures.MANAGER;
import static com.kvs.crm.routing.RoutingFixtures.RAVI;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Template variables (docs/plans/27-template-variables.md): the settings page's rules and what a send gets from them. */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class TemplateVariableServiceIT {

    @Autowired TemplateVariableService variables;
    @Autowired JdbcTemplate jdbc;

    private final UserRef admin = new UserRef(MANAGER, "ADMIN");
    private final UserRef manager = new UserRef(MANAGER, "MANAGER");
    private final UserRef rep = new UserRef(RAVI, "REP");

    @AfterEach
    void clean() {
        TenantContext.runAs(TENANT, () -> {
            jdbc.update("DELETE FROM whatsapp_template WHERE name LIKE 'tv_test%'");
            jdbc.update("DELETE FROM template_variable");
        });
    }

    private <T> T inTenant(java.util.function.Supplier<T> call) {
        return TenantContext.callAs(TENANT, call);
    }

    @Test
    void aCustomValueGetsASourceFromItsLabelAndAUniqueKey() {
        inTenant(() -> variables.create(admin, new CreateBody("Website", "raghavan.example.in", null)));
        Setting second = inTenant(() -> variables.create(admin, new CreateBody("Website", "raghavan.example.org", "our site")));

        assertThat(second.source()).isEqualTo("CUSTOM:website_2");
        Setting first = find("CUSTOM:website");
        assertThat(first.value()).isEqualTo("raghavan.example.in");
        assertThat(first.label()).isEqualTo("Website");
        assertThat(first.custom()).isTrue();
        assertThat(second.fallback()).isEqualTo("our site");
    }

    @Test
    void aBlankValueOrLabelIsRefused() {
        assertThatThrownBy(() -> inTenant(() -> variables.create(admin, new CreateBody(" ", "x", null))))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> inTenant(() -> variables.create(admin, new CreateBody("Phone", "  ", null))))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void theFixedSourcesKeepTheirFallbackTextAndTheBranchOnesHaveNoValueHere() {
        inTenant(() -> variables.update(admin, "DOCTOR", new UpdateBody(null, "our specialist")));
        inTenant(() -> variables.update(admin, "BRANCH_PHONE", new UpdateBody("+91 000", "our branch line")));

        assertThat(find("DOCTOR").fallback()).isEqualTo("our specialist");
        assertThat(find("DOCTOR").defaultFallback()).isEqualTo("our doctor");
        Setting branchPhone = find("BRANCH_PHONE");
        assertThat(branchPhone.value()).isNull();
        assertThat(branchPhone.fallback()).isEqualTo("our branch line");
    }

    @Test
    void aValueInUseByATemplateIsNotRemovedAndTheMessageNamesIt() {
        inTenant(() -> variables.create(admin, new CreateBody("Website", "raghavan.example.in", null)));
        TenantContext.runAs(TENANT, () -> jdbc.update(
                "INSERT INTO whatsapp_template (tenant_id, waba_id, name, body, variables) VALUES (?, '200000000000001', 'tv_test_site', "
                        + "'See {{1}}', CAST(? AS jsonb))", TENANT, "[{\"index\":1,\"source\":\"CUSTOM:website\",\"example\":\"x\"}]"));

        assertThatThrownBy(() -> inTenant(() -> { variables.delete(admin, "CUSTOM:website"); return null; }))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("tv_test_site");

        TenantContext.runAs(TENANT, () -> jdbc.update("DELETE FROM whatsapp_template WHERE name = 'tv_test_site'"));
        inTenant(() -> { variables.delete(admin, "CUSTOM:website"); return null; });
        assertThat(inTenant(() -> variables.list(admin))).noneMatch(s -> s.source().equals("CUSTOM:website"));
    }

    @Test
    void aSendGetsTheCustomValueTheBusinessNameOverrideAndTheFallbacksButNotBlanks() {
        inTenant(() -> variables.create(admin, new CreateBody("Website", "raghavan.example.in", null)));
        inTenant(() -> variables.update(admin, "BUSINESS_NAME", new UpdateBody("Raghavan Hospitals", null)));
        inTenant(() -> variables.update(admin, "PRODUCT", new UpdateBody(null, "our treatments")));
        inTenant(() -> variables.update(admin, "DOCTOR", new UpdateBody(null, "   ")));

        Map<String, String> values = inTenant(() -> TemplateVariableService.sendValues(jdbc));

        assertThat(values).containsEntry("CUSTOM:website", "raghavan.example.in")
                .containsEntry("BUSINESS_NAME", "Raghavan Hospitals")
                .containsEntry("FALLBACK:PRODUCT", "our treatments")
                .doesNotContainKey("FALLBACK:DOCTOR");
    }

    @Test
    void managersRead_butRepsAndManagersCannotChange() {
        assertThat(inTenant(() -> variables.list(manager))).extracting(Setting::source).contains("DOCTOR", "BRANCH_ADDRESS");
        assertThatThrownBy(() -> inTenant(() -> variables.list(rep))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> inTenant(() -> variables.create(manager, new CreateBody("Website", "x", null))))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aSourceThatIsNotOnThePageIsNotFound() {
        assertThatThrownBy(() -> inTenant(() -> variables.update(admin, "NOT_A_SOURCE", new UpdateBody(null, "x"))))
                .isInstanceOf(ApiException.class);
    }

    private Setting find(String source) {
        return inTenant(() -> variables.list(admin)).stream().filter(s -> s.source().equals(source)).findFirst().orElseThrow();
    }
}
