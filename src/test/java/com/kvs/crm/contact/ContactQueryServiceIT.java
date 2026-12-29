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

    @Test
    void aPageHasFiftyContactsAtMostAndTheRestOnTheNextPage() {
        String tag = "Paged " + UUID.randomUUID();
        for (int i = 0; i < 55; i++) {
            conversation(contactNamed(tag + " " + i, false), MAIN_BRANCH);
        }

        ContactQueryService.ContactPage first = TenantCall(() -> contacts.page(manager, tag, null, "all", "name", "asc", 1));
        ContactQueryService.ContactPage second = TenantCall(() -> contacts.page(manager, tag, null, "all", "name", "asc", 2));
        ContactQueryService.ContactPage last = TenantCall(() -> contacts.page(manager, tag, null, "all", "name", "asc", 3));

        assertThat(first.items()).hasSize(25);
        assertThat(second.items()).hasSize(25);
        assertThat(last.items()).hasSize(5);
        assertThat(first.total()).isEqualTo(55);
        assertThat(first.pages()).isEqualTo(3);
        assertThat(first.counts().get("notYet")).isEqualTo(55);
        List<Object> firstIds = first.items().stream().map(m -> m.get("id")).toList();
        assertThat(second.items()).extracting(m -> m.get("id")).doesNotContainAnyElementsOf(firstIds);
        // The download is not paged
        assertThat(TenantCall(() -> contacts.export(manager, tag, null, "all", "name", "asc"))).hasSize(55);
    }

    @Test
    void theTabsCountAndFilterWithTheSearch() {
        String tag = "Tabs " + UUID.randomUUID();
        UUID yes = contactNamed(tag + " yes", true);
        UUID no = contactNamed(tag + " no", false);
        conversation(yes, MAIN_BRANCH);
        conversation(no, MAIN_BRANCH);
        UUID owned = lead(jdbc, yes, "product-a");
        owns(jdbc, owned, RAVI);
        lead(jdbc, no, "product-b");

        ContactQueryService.ContactPage all = TenantCall(() -> contacts.page(admin, tag, null, "all", null, null, 1));
        assertThat(all.total()).isEqualTo(2);
        assertThat(all.counts()).containsEntry("all", 2).containsEntry("openLead", 2)
                .containsEntry("noOwner", 1).containsEntry("consented", 1).containsEntry("notYet", 1);
        assertThat(TenantCall(() -> contacts.page(admin, tag, null, "noOwner", null, null, 1)).items())
                .extracting(m -> m.get("id")).containsExactly(no);
        assertThat(TenantCall(() -> contacts.page(admin, tag, null, "consented", null, null, 1)).items())
                .extracting(m -> m.get("id")).containsExactly(yes);
        assertThat(TenantCall(() -> contacts.page(admin, tag, null, "notYet", null, null, 1)).items())
                .extracting(m -> m.get("id")).containsExactly(no);
    }

    @Test
    void theNameSortRunsOverTheWholeListAndGoesBothWays() {
        String tag = "Sorted " + UUID.randomUUID();
        UUID a = contactNamed(tag + " A", false);
        UUID b = contactNamed(tag + " B", false);
        UUID c = contactNamed(tag + " C", false);
        for (UUID x : List.of(a, b, c)) {
            conversation(x, MAIN_BRANCH);
        }

        assertThat(TenantCall(() -> contacts.page(manager, tag, null, "all", "name", "desc", 1)).items())
                .extracting(m -> m.get("id")).containsExactly(c, b, a);
        assertThat(TenantCall(() -> contacts.page(manager, tag, null, "all", "name", "asc", 1)).items())
                .extracting(m -> m.get("id")).containsExactly(a, b, c);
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

    @Test
    void theNumberFilterKeepsTheContactsWhoseLeadCameInOnThatNumber() {
        String name = "Contact Kappa " + UUID.randomUUID();
        UUID onWhatsApp = contactNamed(name + " whatsapp", true);
        UUID onCall = contactNamed(name + " call", true);
        UUID noNumber = contactNamed(name + " none", true);
        conversation(onWhatsApp, MAIN_BRANCH);
        conversation(onCall, MAIN_BRANCH);
        conversation(noNumber, MAIN_BRANCH);
        UUID dealWhatsApp = lead(jdbc, onWhatsApp, "product-a");
        UUID dealCall = lead(jdbc, onCall, "product-a");
        UUID dealNone = lead(jdbc, noNumber, "product-a");
        jdbc.update("UPDATE acmedata.deals SET entry_number = ? WHERE id = ?", "1472233762638906", dealWhatsApp);
        jdbc.update("UPDATE acmedata.deals SET entry_number = ? WHERE id = ?", "+919900000091", dealCall);
        jdbc.update("UPDATE acmedata.deals SET entry_number = NULL WHERE id = ?", dealNone);

        var whatsApp = TenantCall(() -> contacts.page(manager, name, null, "1472233762638906", "all", "last", "asc", 1));
        assertThat(whatsApp.items()).extracting(m -> m.get("id")).containsExactly(onWhatsApp);
        assertThat(whatsApp.counts().get("all")).isEqualTo(1);

        var call = TenantCall(() -> contacts.page(manager, name, null, "+919900000091", "all", "last", "asc", 1));
        assertThat(call.items()).extracting(m -> m.get("id")).containsExactly(onCall);

        var none = TenantCall(() -> contacts.page(manager, name, null, "none", "all", "last", "asc", 1));
        assertThat(none.items()).extracting(m -> m.get("id")).containsExactly(noNumber);

        var everyone = TenantCall(() -> contacts.page(manager, name, null, null, "all", "last", "asc", 1));
        assertThat(everyone.items()).hasSize(3);
    }

    @Test
    void theNumbersFilterListsTheRegisteredWhatsAppNumber() {
        List<ContactQueryService.BusinessNumber> numbers = TenantCall(() -> contacts.numbers(manager));
        assertThat(numbers).extracting(ContactQueryService.BusinessNumber::entryNumber).contains("1472233762638906");
    }
}
