package com.kvs.crm.contact;

import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.contact.service.ContactQueryService;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The contacts view: who may see it, and the search and filters. */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class ContactQueryServiceIT {

    @Autowired ContactQueryService contacts;
    @Autowired JdbcTemplate jdbc;

    private final UserRef manager = new UserRef(MANAGER, "MANAGER");
    private final UserRef rep = new UserRef(RAVI, "REP");
    private final UserRef admin = new UserRef(MANAGER, "ADMIN");

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        tenantNumber(jdbc, "1472233762638906", true);
    }

    @Test
    void aRepCannotOpenTheContactsView() {
        assertThatThrownBy(() -> TenantRun(() -> contacts.list(rep, null, null, null)))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aManagerSeesAContactWithAConversationAtTheirBranchAndItsOpenLead() {
        String name = "Contact Zeta " + UUID.randomUUID();
        UUID contact = contactNamed(name, true);
        conversation(contact, MAIN_BRANCH);
        lead(jdbc, contact, "product-a");

        List<Map<String, Object>> found = TenantCall(() -> contacts.list(manager, name, null, null));

        assertThat(found).hasSize(1);
        assertThat(found.get(0).get("name")).isEqualTo(name);
        assertThat(found.get(0).get("openLeads")).isEqualTo(1);
        assertThat(found.get(0).get("branchNames")).isNotNull();
    }

    @Test
    void aContactWithNoConversationIsNotListedToAManager() {
        String name = "Contact Eta " + UUID.randomUUID();
        contactNamed(name, true);

        List<Map<String, Object>> found = TenantCall(() -> contacts.list(manager, name, null, null));

        assertThat(found).isEmpty();
    }

    @Test
    void theConsentFilterSplitsContactsByWhetherTheyHaveWrittenToUs() {
        String name = "Contact Theta " + UUID.randomUUID();
        UUID yes = contactNamed(name + " yes", true);
        UUID no = contactNamed(name + " no", false);
        conversation(yes, MAIN_BRANCH);
        conversation(no, MAIN_BRANCH);

        List<Map<String, Object>> consented = TenantCall(() -> contacts.list(admin, name, null, "yes"));
        List<Map<String, Object>> notConsented = TenantCall(() -> contacts.list(admin, name, null, "no"));

        assertThat(consented).extracting(m -> m.get("id")).containsExactly(yes);
        assertThat(notConsented).extracting(m -> m.get("id")).containsExactly(no);
    }

    @Test
    void aBadConsentFilterIsRefused() {
        assertThatThrownBy(() -> TenantCall(() -> contacts.list(admin, null, null, "maybe")))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aRepCannotOpenAContactDetail() {
        UUID contact = contactNamed("Contact Iota " + UUID.randomUUID(), true);
        conversation(contact, MAIN_BRANCH);

        assertThatThrownBy(() -> TenantRun(() -> contacts.detail(rep, contact)))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aManagerSeesTheConversationsOfAContactInTheirBranch() {
        UUID contact = contactNamed("Contact Kappa " + UUID.randomUUID(), true);
        conversation(contact, MAIN_BRANCH);
        lead(jdbc, contact, "product-a");

        Map<String, Object> detail = TenantCall(() -> contacts.detail(manager, contact));

        assertThat((List<?>) detail.get("conversations")).hasSize(1);
        // The stage's name is for reading; its code is the one /leads and the list use
        Map<?, ?> open = (Map<?, ?>) ((List<?>) detail.get("openLeads")).get(0);
        assertThat(open.get("stageCode")).isEqualTo("NEW");
        assertThat(open.get("stage")).isEqualTo(jdbc.queryForObject("SELECT name FROM " + SCHEMA + ".pipeline_stages WHERE code = 'NEW' LIMIT 1", String.class));
    }

    /** A contact has at most one open lead per branch, so two open leads are at two branches */
    @Test
    void eachContactHasItsOpenLeadsAndAManagerSeesOnlyThoseAtTheirBranches() {
        String name = "Contact Lambda " + UUID.randomUUID();
        UUID contact = contactNamed(name, true);
        conversation(contact, MAIN_BRANCH);
        UUID branch = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".branch (tenant_id, code, name) VALUES (?, ?, 'Contacts IT branch') RETURNING id",
                UUID.class, TENANT, "CIT" + System.nanoTime());
        try {
            closedLead(jdbc, contact, RAVI);
            UUID other = lead(jdbc, contact, "product-b");
            jdbc.update("UPDATE " + SCHEMA + ".deals SET branch_id = ? WHERE id = ?", branch, other);
            UUID mine = lead(jdbc, contact, "product-a");
            owns(jdbc, mine, RAVI);

            Map<String, Object> forManager = TenantCall(() -> contacts.list(manager, name, null, null)).get(0);
            Map<String, Object> forAdmin = TenantCall(() -> contacts.list(admin, name, null, null)).get(0);

            assertThat(leadsOf(forManager)).extracting(m -> m.get("id")).containsExactly(mine);
            assertThat(leadsOf(forAdmin)).extracting(m -> m.get("id")).containsExactlyInAnyOrder(mine, other);
            Map<String, Object> owned = leadOf(forAdmin, mine);
            assertThat(owned.get("product")).isEqualTo("product-a");
            assertThat(owned.get("stage")).isEqualTo("NEW");
            assertThat(owned.get("ownerId")).isEqualTo(RAVI);
            assertThat(owned.get("ownerName")).isNotNull();
            assertThat(leadOf(forAdmin, other).get("ownerId")).isNull();
        } finally {
            cleanLeads(jdbc);
            jdbc.update("DELETE FROM " + SCHEMA + ".branch WHERE id = ?", branch);
        }
    }

    @Test
    void theLatestMessageComesFirstWhateverTheName() {
        String tag = UUID.randomUUID().toString();
        UUID older = contactNamed("Aaa " + tag, true);
        UUID newest = contactNamed("Zzz " + tag, true);
        UUID never = contactNamed("Mmm " + tag, false);
        for (UUID c : List.of(older, newest, never)) {
            conversation(c, MAIN_BRANCH);
        }
        jdbc.update("UPDATE " + SCHEMA + ".conversations SET last_message_at = now() - interval '2 days' WHERE contact_id = ?", older);
        jdbc.update("UPDATE " + SCHEMA + ".conversations SET last_message_at = NULL WHERE contact_id = ?", never);

        List<Map<String, Object>> found = TenantCall(() -> contacts.list(manager, tag, null, null));

        assertThat(found).extracting(m -> m.get("id")).containsExactly(newest, older, never);
        assertThat(leadsOf(found.get(0))).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> leadsOf(Map<String, Object> row) {
        return (List<Map<String, Object>>) row.get("leads");
    }

    private static Map<String, Object> leadOf(Map<String, Object> row, UUID id) {
        return leadsOf(row).stream().filter(m -> id.equals(m.get("id"))).findFirst().orElseThrow();
    }

    private UUID contactNamed(String name, boolean consented) {
        UUID id = contact(jdbc, nextPhone(), "en");
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET name = ?, consent_at = " + (consented ? "now()" : "NULL") + " WHERE id = ?",
                name, id);
        return id;
    }

    private void conversation(UUID contact, UUID branch) {
        jdbc.update("INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, last_message_at, last_message_text) "
                + "VALUES (?, ?, ?, now(), 'hello')", TENANT, contact, branch);
    }

    private static <T> T TenantCall(java.util.function.Supplier<T> call) {
        return com.kvs.core.tenancy.TenantContext.callAs(TENANT, call);
    }

    private static void TenantRun(Runnable call) {
        com.kvs.core.tenancy.TenantContext.runAs(TENANT, call);
    }
}
