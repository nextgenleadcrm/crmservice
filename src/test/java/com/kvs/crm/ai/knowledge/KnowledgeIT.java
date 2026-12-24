package com.kvs.crm.ai.knowledge;

import com.kvs.crm.ai.config.AiRateLimiter;
import com.kvs.crm.ai.provider.AiGateway;
import com.kvs.crm.ai.provider.AiPrompt;
import com.kvs.crm.ai.provider.AiRawAnswer;
import com.kvs.crm.ai.provider.AiRawAnswer.Stop;
import com.kvs.crm.ai.provider.AiRawAnswer.Usage;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.channel.service.SettingsRateLimiter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.MAIN_BRANCH;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static com.kvs.crm.routing.RoutingFixtures.cleanLeads;
import static com.kvs.crm.routing.RoutingFixtures.contact;
import static com.kvs.crm.routing.RoutingFixtures.lead;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The knowledge base over HTTP, and what of it reaches the model, with a stub model */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class KnowledgeIT {

    @Autowired TestRestTemplate rest;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired AiRateLimiter limiter;
    @Autowired SettingsRateLimiter settingsLimiter;
    @MockBean AiGateway gateway;

    UUID otherBranch;

    @BeforeEach
    void setUp() {
        clean();
        otherBranch = jdbc.queryForObject("INSERT INTO acmedata.branch (tenant_id, code, name) VALUES (?, 'ai-kb', 'AI KB Branch') RETURNING id", UUID.class, TENANT);
        when(gateway.generate(any(), any())).thenReturn(new AiRawAnswer(Stop.DONE,
                "{\"action\":\"reply\",\"reply\":\"Yes\",\"reason\":\"none\",\"language\":\"en\"}", new Usage(1, 1, 0, 0)));
        assertThat(call("admin@test", HttpMethod.PUT, "/config", Map.of("provider", "BEDROCK", "model", "in.anthropic.claude-haiku-5-5",
                "apiKey", "sk-knowledge-it", "indiaConfirmed", true, "enabled", true)).getStatusCode().value()).isEqualTo(200);
    }

    @AfterEach
    void clean() {
        cleanLeads(jdbc);
        for (String table : List.of("ai_knowledge_doc", "ai_config", "ai_usage_log")) {
            jdbc.update("DELETE FROM acmedata." + table);
        }
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'ai'");
        jdbc.update("DELETE FROM acmedata.branch WHERE code = 'ai-kb'");
        limiter.reset();
        settingsLimiter.reset();
    }

    private <T> ResponseEntity<T> call(String who, HttpMethod method, String path, Object body, Class<T> type) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(auth.login(who, "Password@123").accessToken());
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange("/api/v1/ai" + path, method, new HttpEntity<>(body, headers), type);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ResponseEntity<Map<String, Object>> call(String who, HttpMethod method, String path, Object body) {
        return (ResponseEntity) call(who, method, path, body, Map.class);
    }

    private static Map<String, Object> doc(String title, String content, UUID branch) {
        Map<String, Object> body = new HashMap<>(Map.of("title", title, "content", content));
        body.put("branchId", branch);
        return body;
    }

    private String add(String title, String content, UUID branch) {
        ResponseEntity<Map<String, Object>> added = call("admin@test", HttpMethod.POST, "/knowledge", doc(title, content, branch));
        assertThat(added.getStatusCode().value()).isEqualTo(200);
        return (String) added.getBody().get("id");
    }

    /** More than the five pieces that go in without a search */
    private void addOthers() {
        for (String other : List.of("Canteen", "Blood bank", "Pharmacy", "Ambulance", "Chapel", "Laundry")) {
            add(other, "The " + other.toLowerCase() + " is on the ground floor.", null);
        }
    }

    @SuppressWarnings("unchecked")
    private List<String> titlesFor(String question, UUID branch) {
        Map<String, Object> body = new HashMap<>(Map.of("messages", List.of(Map.of("role", "user", "content", question))));
        body.put("branchId", branch);
        ResponseEntity<Map<String, Object>> answer = call("manager@test", HttpMethod.POST, "/playground", body);
        assertThat(answer.getStatusCode().value()).isEqualTo(200);
        return (List<String>) answer.getBody().get("knowledge");
    }

    private String lastKnowledge() {
        ArgumentCaptor<AiPrompt> prompt = ArgumentCaptor.forClass(AiPrompt.class);
        verify(gateway, atLeastOnce()).generate(any(), prompt.capture());
        String dynamic = prompt.getValue().dynamicSystem();
        return dynamic.substring(dynamic.indexOf("KNOWLEDGE:"));
    }

    private void assertError(ResponseEntity<Map<String, Object>> response, int status, String code) {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(response.getBody()).containsEntry("error", code);
    }

    @Test
    void adminsWriteManagersReadAndRepsSeeNothing() {
        String id = add("  Visiting   hours ", "4 PM to 6 PM", MAIN_BRANCH);
        Map<?, ?>[] list = call("manager@test", HttpMethod.GET, "/knowledge", null, Map[].class).getBody();
        assertThat(list).hasSize(1);
        assertThat(list[0].get("title")).isEqualTo("Visiting hours");
        assertThat(list[0].get("characters")).isEqualTo(12);
        assertThat(list[0].get("branchName")).isNotNull();
        assertThat(list[0].get("updatedBy")).isNotNull();
        assertThat(call("manager@test", HttpMethod.GET, "/knowledge/" + id, null).getBody()).containsEntry("content", "4 PM to 6 PM");

        assertError(call("manager@test", HttpMethod.POST, "/knowledge", doc("t", "c", null)), 403, "admins_only");
        assertError(call("manager@test", HttpMethod.PUT, "/knowledge/" + id, doc("t", "c", null)), 403, "admins_only");
        assertError(call("manager@test", HttpMethod.DELETE, "/knowledge/" + id, null), 403, "admins_only");
        assertError(call("rep1@test", HttpMethod.GET, "/knowledge", null), 403, "managers_only");
        assertError(call("rep1@test", HttpMethod.GET, "/knowledge/" + id, null), 403, "managers_only");
    }

    @Test
    void savingAgainMakesThePiecesAgainAndDeletingRemovesThem() {
        String id = add("Fees", ("General Medicine: Rs 500. ").repeat(100), null);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.ai_knowledge_chunk", Integer.class)).isGreaterThan(3);
        assertThat(call("admin@test", HttpMethod.PUT, "/knowledge/" + id, doc("Fees", "General Medicine: Rs 600", MAIN_BRANCH)).getStatusCode().value()).isEqualTo(200);
        assertThat(jdbc.queryForMap("SELECT content, branch_id FROM acmedata.ai_knowledge_chunk"))
                .containsEntry("content", "Fees\nGeneral Medicine: Rs 600").containsEntry("branch_id", MAIN_BRANCH);
        assertThat(call("admin@test", HttpMethod.DELETE, "/knowledge/" + id, null).getStatusCode().value()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.ai_knowledge_chunk", Integer.class)).isZero();
        assertThat(jdbc.queryForList("SELECT action FROM acmedata.settings_audit WHERE area = 'ai' AND action LIKE 'knowledge%' ORDER BY id", String.class))
                .containsExactly("knowledge_added", "knowledge_changed", "knowledge_deleted");
        assertThat(call("admin@test", HttpMethod.DELETE, "/knowledge/" + id, null).getStatusCode().value()).isEqualTo(404);
        assertThat(call("admin@test", HttpMethod.PUT, "/knowledge/" + id, doc("a", "b", null)).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void aDocumentNeedsATitleATextAndAKnownBranch() {
        assertError(call("admin@test", HttpMethod.POST, "/knowledge", doc(" ", "c", null)), 400, "bad_title");
        assertError(call("admin@test", HttpMethod.POST, "/knowledge", doc("t", "\u0000 ", null)), 400, "bad_content");
        assertError(call("admin@test", HttpMethod.POST, "/knowledge", doc("t", "x".repeat(50_001), null)), 400, "bad_content");
        assertError(call("admin@test", HttpMethod.POST, "/knowledge", doc("t", "c", UUID.randomUUID())), 400, "unknown_branch");
        // A document of a branch that was closed can still be corrected, but no new one is written for it
        String id = add("Floor plan", "Two floors", otherBranch);
        jdbc.update("UPDATE acmedata.branch SET active = false WHERE id = ?", otherBranch);
        assertThat(call("admin@test", HttpMethod.PUT, "/knowledge/" + id, doc("Floor plan", "Three floors", otherBranch)).getStatusCode().value()).isEqualTo(200);
        assertError(call("admin@test", HttpMethod.POST, "/knowledge", doc("t", "c", otherBranch)), 400, "unknown_branch");
    }

    @Test
    void aFewDocumentsAllGoInAndMoreAreSearched() {
        assertThat(titlesFor("Is there parking?", null)).isEmpty();
        assertThat(lastKnowledge()).contains("nothing found");
        add("Parking", "Free parking behind the building.", null);
        assertThat(titlesFor("Hello", null)).containsExactly("Parking");
        assertThat(lastKnowledge()).contains("Parking\nFree parking behind the building.");

        addOthers();
        assertThat(titlesFor("Hello, how are you?", null)).isEmpty();
        assertThat(titlesFor("Can I park? Is parking free?", null)).containsExactly("Parking");
    }

    @Test
    void anotherBranchsDocumentIsNeverUsed() {
        add("Fees main", "Consultation fee Rs 500", MAIN_BRANCH);
        add("Fees other", "Consultation fee Rs 900", otherBranch);
        // Both with everything going in and with the search
        for (int round = 0; round < 2; round++) {
            assertThat(titlesFor("consultation fee?", MAIN_BRANCH)).contains("Fees main").doesNotContain("Fees other");
            assertThat(titlesFor("consultation fee?", otherBranch)).contains("Fees other").doesNotContain("Fees main");
            assertThat(titlesFor("consultation fee?", null)).doesNotContain("Fees main", "Fees other");
            if (round == 0) {
                addOthers();
            }
        }
    }

    @Test
    void hindiAndHinglishQuestionsFindTheirDocument() {
        addOthers();
        add("मिलने का समय", "मरीज़ से मिलने का समय शाम 4 बजे से 6 बजे तक है।", null);
        add("Consultation charges", "General Medicine: Rs 500.", null);
        add("How to reach us", "Our address is 12 Station Road.", null);
        assertThat(titlesFor("मरीज़ से कब मिल सकते हैं?", null)).contains("मिलने का समय");
        assertThat(titlesFor("Patient se milne ka samay?", null)).contains("मिलने का समय");
        assertThat(titlesFor("visiting hours please", null)).contains("मिलने का समय");
        assertThat(titlesFor("डॉक्टर की फीस कितनी है?", null)).contains("Consultation charges");
        assertThat(titlesFor("Hospital kahan hai?", null)).contains("How to reach us");
    }

    @Test
    void aDraftUsesTheLeadsBranch() {
        add("Fees main", "Consultation fee Rs 500", MAIN_BRANCH);
        add("Fees other", "Consultation fee Rs 900", otherBranch);
        UUID contact = contact(jdbc, "+919900000751", null);
        UUID conversation = jdbc.queryForObject("INSERT INTO acmedata.conversations (tenant_id, contact_id, branch_id, last_inbound_at) "
                + "VALUES (?, ?, ?, now()) RETURNING id", UUID.class, TENANT, contact, MAIN_BRANCH);
        UUID deal = lead(jdbc, contact, null);
        jdbc.update("UPDATE acmedata.deals SET conversation_id = ? WHERE id = ?", conversation, deal);
        jdbc.update("INSERT INTO acmedata.messages (tenant_id, conversation_id, sender_type, content_text) VALUES (?, ?, 'customer', 'What is the fee?')",
                TENANT, conversation);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(auth.login("manager@test", "Password@123").accessToken());
        assertThat(rest.exchange("/api/v1/leads/" + deal + "/ai/draft", HttpMethod.POST, new HttpEntity<>(headers), Map.class).getStatusCode().value()).isEqualTo(200);
        assertThat(lastKnowledge()).contains("Rs 500").doesNotContain("Rs 900");
    }
}
