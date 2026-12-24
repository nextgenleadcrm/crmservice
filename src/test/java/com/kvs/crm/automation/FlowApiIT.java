package com.kvs.crm.automation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.automation.service.FlowService;
import com.kvs.crm.automation.service.FlowService.CreateBody;
import com.kvs.crm.automation.service.FlowService.FlowBody;
import com.kvs.crm.automation.service.FlowService.FlowDetail;
import com.kvs.crm.automation.service.FlowService.NodeBody;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The flows API (plan 16, "API"): drafts, saving with the validator, activation, copies, deletion */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class FlowApiIT {

    static final UserRef ADMIN = new UserRef(UUID.fromString("a0000000-0000-4000-8000-000000000001"), "ADMIN");
    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");

    @Autowired FlowService flows;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".flow");
    }

    private static <T> T asTenant(java.util.function.Supplier<T> call) {
        return TenantContext.callAs(TENANT, call);
    }

    private FlowDetail leadIntake() {
        return asTenant(() -> flows.create(ADMIN, new CreateBody(null, "lead_intake", null, null)));
    }

    /** The flow as it is, with one step changed to point at a step that does not exist */
    private FlowBody broken(FlowDetail flow) {
        List<NodeBody> nodes = flow.nodes().stream()
                .map(n -> new NodeBody(n.key(), n.type(), n.config(), n.x(), n.y()))
                .toList();
        List<NodeBody> changed = new java.util.ArrayList<>(nodes);
        changed.replaceAll(n -> n.key().equals("ask_branch")
                ? new NodeBody("ask_branch", "send_list", json.createObjectNode().put("source", "branches").put("next", "nowhere"), 0, 0)
                : n);
        return new FlowBody(flow.name(), flow.description(), flow.triggerType(), flow.triggerConfig(), flow.branchId(),
                flow.entryNodeKey(), changed);
    }

    @Test
    void aLeadIntakeStarterIsAValidDraft() {
        FlowDetail flow = leadIntake();
        assertThat(flow.status()).isEqualTo("DRAFT");
        assertThat(flow.triggerType()).isEqualTo("NEW_LEAD");
        assertThat(flow.nodes()).extracting(n -> n.key()).contains("start", "ask_language", "ask_product", "ask_doctor", "ask_branch", "route");
        assertThat(flow.issues()).noneMatch(i -> "error".equals(i.severity()));
        assertThat(flow.canActivate()).isTrue();
    }

    @Test
    void aDraftSavesWithItsProblemsAndCannotBeActivated() {
        FlowDetail flow = leadIntake();
        FlowDetail saved = asTenant(() -> flows.save(ADMIN, flow.id(), broken(flow)));

        assertThat(saved.status()).isEqualTo("DRAFT");
        assertThat(saved.issues()).extracting(i -> i.code()).contains("missing_target");
        assertThat(saved.canActivate()).isFalse();
        assertThatThrownBy(() -> asTenant(() -> flows.activate(ADMIN, flow.id())))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("flow_invalid"));
    }

    @Test
    void anActiveFlowIsLockedUntilItIsDeactivated() {
        FlowDetail flow = leadIntake();
        FlowDetail active = asTenant(() -> flows.activate(ADMIN, flow.id()));
        assertThat(active.status()).isEqualTo("ACTIVE");
        // The draft starts at version 1; each activation bumps it (plan 16)
        assertThat(active.version()).isEqualTo(2);

        assertThatThrownBy(() -> asTenant(() -> flows.save(ADMIN, flow.id(), broken(flow))))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("flow_active"));
        assertThatThrownBy(() -> asTenant(() -> flows.delete(ADMIN, flow.id())))
                .isInstanceOf(ApiException.class);

        FlowDetail draft = asTenant(() -> flows.deactivate(ADMIN, flow.id()));
        assertThat(draft.status()).isEqualTo("DRAFT");
        assertThat(asTenant(() -> flows.activate(ADMIN, flow.id())).version()).isEqualTo(3);
    }

    @Test
    void onlyOneActiveLeadFlowAnswersNewLeads() {
        FlowDetail first = leadIntake();
        asTenant(() -> flows.activate(ADMIN, first.id()));

        FlowDetail second = leadIntake();
        assertThatThrownBy(() -> asTenant(() -> flows.activate(ADMIN, second.id())))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("lead_flow_taken"));
        assertThat(asTenant(() -> flows.get(ADMIN, second.id())).status()).isEqualTo("DRAFT");
    }

    @Test
    void aRepReadsOnlyTheFlowsThatAreOn() {
        UserRef rep = new UserRef(RAVI, "REP");
        FlowDetail draft = leadIntake();
        FlowDetail on = asTenant(() -> flows.activate(ADMIN, leadIntake().id()));

        assertThat(asTenant(() -> flows.list(rep))).extracting(f -> f.id()).containsExactly(on.id());
        assertThat(asTenant(() -> flows.list(MANAGER_USER))).extracting(f -> f.id()).contains(on.id(), draft.id());
        assertThat(asTenant(() -> flows.get(rep, on.id())).nodes()).isNotEmpty();
        assertThatThrownBy(() -> asTenant(() -> flows.get(rep, draft.id())))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("not_found"));
        // Reading is all: runs and changes stay closed to reps
        assertThatThrownBy(() -> asTenant(() -> flows.runs(rep, on.id(), null, 0, 10))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> asTenant(() -> flows.deactivate(rep, on.id()))).isInstanceOf(ApiException.class);
    }

    @Test
    void aDeletedDraftIsGone() {
        FlowDetail flow = leadIntake();
        assertThat(asTenant(() -> flows.delete(ADMIN, flow.id())).result()).isEqualTo("deleted");
        assertThatThrownBy(() -> asTenant(() -> flows.get(ADMIN, flow.id())))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("not_found"));
    }

    @Test
    void aFlowWithRunsIsArchivedInsteadOfDeleted() {
        FlowDetail flow = leadIntake();
        UUID contact = contact(jdbc, "+919900000778", null);
        jdbc.update("INSERT INTO " + SCHEMA + ".flow_run (tenant_id, flow_id, flow_version, contact_id, status) "
                + "VALUES (?, ?, 1, ?, 'COMPLETED')", TENANT, flow.id(), contact);
        assertThat(asTenant(() -> flows.delete(ADMIN, flow.id())).result()).isEqualTo("archived");
        assertThat(asTenant(() -> flows.get(ADMIN, flow.id())).status()).isEqualTo("ARCHIVED");
    }

    @Test
    void aCopyIsADraftWithTheSameSteps() {
        FlowDetail flow = leadIntake();
        FlowDetail copy = asTenant(() -> flows.duplicate(ADMIN, flow.id()));
        assertThat(copy.id()).isNotEqualTo(flow.id());
        assertThat(copy.status()).isEqualTo("DRAFT");
        assertThat(copy.name()).endsWith("(copy)");
        assertThat(copy.nodes()).hasSameSizeAs(flow.nodes());
    }

    @Test
    void managersCanReadButNotWrite() {
        FlowDetail flow = leadIntake();
        assertThat(asTenant(() -> flows.list(MANAGER_USER))).isNotEmpty();
        assertThat(asTenant(() -> flows.get(MANAGER_USER, flow.id())).id()).isEqualTo(flow.id());
        assertThatThrownBy(() -> asTenant(() -> flows.create(MANAGER_USER, new CreateBody("x", "blank", "MANUAL", null))))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aManualFlowCanBeTurnedOnAndAKeywordFlowCannotYet() {
        FlowDetail manual = asTenant(() -> flows.create(ADMIN, new CreateBody("Product sale", "blank", "MANUAL", null)));
        NodeBody start = new NodeBody("start", "start", json.createObjectNode().put("next", "route"), 0, 0);
        NodeBody route = new NodeBody("route", "route", json.createObjectNode(), 0, 100);
        asTenant(() -> flows.save(ADMIN, manual.id(), new FlowBody(manual.name(), null, "MANUAL", json.createObjectNode(), null, "start",
                List.of(start, route))));
        assertThat(asTenant(() -> flows.activate(ADMIN, manual.id())).status()).isEqualTo("ACTIVE");

        FlowDetail keyword = asTenant(() -> flows.create(ADMIN, new CreateBody("Price words", "blank", "KEYWORD", null)));
        assertThatThrownBy(() -> asTenant(() -> flows.activate(ADMIN, keyword.id())))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("trigger_not_supported"));
    }

    @Test
    void aDraftCanBecomeAHandOverFlowAndThenRunsBesideTheActiveNewLeadFlow() {
        // "1.Outside" answers new leads and hands over to "2.Lead intake", which therefore cannot also be a new-lead flow
        FlowDetail first = leadIntake();
        asTenant(() -> flows.activate(ADMIN, first.id()));
        FlowDetail second = leadIntake();
        assertThatThrownBy(() -> asTenant(() -> flows.activate(ADMIN, second.id())))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("lead_flow_taken"));

        FlowBody asHandOver = new FlowBody(second.name(), second.description(), "MANUAL", second.triggerConfig(), null,
                second.entryNodeKey(), second.nodes().stream().map(n -> new NodeBody(n.key(), n.type(), n.config(), n.x(), n.y())).toList());
        FlowDetail saved = asTenant(() -> flows.save(ADMIN, second.id(), asHandOver));
        assertThat(saved.triggerType()).isEqualTo("MANUAL");
        assertThat(asTenant(() -> flows.activate(ADMIN, second.id())).status()).isEqualTo("ACTIVE");
        // The new-lead flow is still the one that answers
        assertThat(asTenant(() -> flows.get(ADMIN, first.id())).status()).isEqualTo("ACTIVE");
    }

    @Test
    void aHandOverNeedsItsTargetOnAndKeepsItOn() {
        // The target: a handed-over flow, still a draft
        FlowDetail target = asTenant(() -> flows.create(ADMIN, new CreateBody("Questions", "blank", "MANUAL", null)));
        asTenant(() -> flows.save(ADMIN, target.id(), new FlowBody(target.name(), null, "MANUAL", json.createObjectNode(), null, "start",
                List.of(new NodeBody("start", "start", json.createObjectNode().put("next", "route"), 0, 0),
                        new NodeBody("route", "route", json.createObjectNode(), 0, 100)))));
        // The flow that hands over to it
        FlowDetail source = asTenant(() -> flows.create(ADMIN, new CreateBody("Outside hours", "blank", "MANUAL", null)));
        FlowDetail saved = asTenant(() -> flows.save(ADMIN, source.id(), new FlowBody(source.name(), null, "MANUAL", json.createObjectNode(), null, "start",
                List.of(new NodeBody("start", "start", json.createObjectNode().put("next", "hand"), 0, 0),
                        new NodeBody("hand", "start_flow", json.createObjectNode().put("flow", target.id().toString()), 0, 100)))));

        // Target off: an error on the hand-over step, and the flow cannot be turned on
        assertThat(saved.issues()).anySatisfy(i -> {
            assertThat(i.code()).isEqualTo("target_off");
            assertThat(i.nodeKey()).isEqualTo("hand");
        });
        assertThatThrownBy(() -> asTenant(() -> flows.activate(ADMIN, source.id())))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("flow_invalid"));

        // Target on first, then the flow that hands over
        asTenant(() -> flows.activate(ADMIN, target.id()));
        assertThat(asTenant(() -> flows.get(ADMIN, source.id())).issues()).noneMatch(i -> i.code().startsWith("target_"));
        asTenant(() -> flows.activate(ADMIN, source.id()));

        // The target cannot be turned off while an active flow hands over to it
        assertThatThrownBy(() -> asTenant(() -> flows.deactivate(ADMIN, target.id())))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("flow_in_use"));
        // Turned off in the right order, both go
        asTenant(() -> flows.deactivate(ADMIN, source.id()));
        assertThat(asTenant(() -> flows.deactivate(ADMIN, target.id())).status()).isEqualTo("DRAFT");
    }

    @Test
    void aStarterThatDoesNotExistIsRefused() {
        assertThatThrownBy(() -> asTenant(() -> flows.create(ADMIN, new CreateBody("Survey", "survey", "MANUAL", null))))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("starter_unavailable"));
    }

    @Test
    void anAgentStepSavesButNeedsTheAgentBeforeTheFlowIsTurnedOn() {
        jdbc.update("DELETE FROM acmedata.ai_config");
        FlowDetail flow = asTenant(() -> flows.create(ADMIN, new CreateBody("Questions", "blank", "MANUAL", null)));
        FlowDetail saved = asTenant(() -> flows.save(ADMIN, flow.id(), new FlowBody(flow.name(), null, "MANUAL", json.createObjectNode(), null, "start",
                List.of(new NodeBody("start", "start", json.createObjectNode().put("next", "agent"), 0, 0),
                        new NodeBody("agent", "ai_reply", json.createObjectNode().put("maxTurns", 2).put("next", "route").put("handoff_next", "route"), 0, 100),
                        new NodeBody("route", "route", json.createObjectNode(), 0, 200)))));
        assertThat(saved.issues()).singleElement().satisfies(i -> {
            assertThat(i.code()).isEqualTo("ai_not_configured");
            assertThat(i.nodeKey()).isEqualTo("agent");
        });
        assertThat(saved.canActivate()).isFalse();
    }
}
