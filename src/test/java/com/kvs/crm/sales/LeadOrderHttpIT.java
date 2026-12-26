package com.kvs.crm.sales;

import com.fasterxml.jackson.databind.JsonNode;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.notification.WithFakeExpo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Over HTTP: the optional version of PUT /leads/{id}/order, with the same answer as PATCH /leads/{id} on a stale one, and clearing a follow-up */
class LeadOrderHttpIT extends WithFakeExpo {

    @Autowired AuthService auth;

    @BeforeEach
    @AfterEach
    void clean() {
        cleanLeads(jdbc);
    }

    @Test
    void aStaleVersionGetsTheAnswerOfThePatchAndNoVersionIsNotChecked() {
        UUID lead = newLead(jdbc, null, null);
        owns(jdbc, lead, RAVI);
        String token = auth.login("ravi@acme.example.test", SEED_PASSWORD).accessToken();
        String path = "/api/v1/leads/" + lead;
        int version = call(HttpMethod.GET, path, token, null).getBody().path("version").asInt();

        ResponseEntity<JsonNode> saved = call(HttpMethod.PUT, path + "/order", token, Map.of("quantity", 1, "version", version));
        assertThat(saved.getStatusCode().value()).isEqualTo(200);
        assertThat(saved.getBody().path("version").asInt()).isEqualTo(version + 1);

        ResponseEntity<JsonNode> order = call(HttpMethod.PUT, path + "/order", token, Map.of("quantity", 2, "version", version));
        ResponseEntity<JsonNode> patch = call(HttpMethod.PATCH, path, token, Map.of("notes", "x", "version", version));
        assertThat(order.getStatusCode().value()).isEqualTo(409).isEqualTo(patch.getStatusCode().value());
        assertThat(order.getBody().path("error").asText()).isEqualTo("version_conflict");
        assertThat(order.getBody()).isEqualTo(patch.getBody());

        assertThat(call(HttpMethod.PUT, path + "/order", token, Map.of("quantity", 3)).getBody().path("quantity").asInt()).isEqualTo(3);
    }

    @Test
    void clearFollowUpTakesTheDateAwayAndANullDateKeepsIt() {
        UUID lead = newLead(jdbc, null, null);
        owns(jdbc, lead, RAVI);
        String token = auth.login("ravi@acme.example.test", SEED_PASSWORD).accessToken();
        String path = "/api/v1/leads/" + lead;

        assertThat(call(HttpMethod.PATCH, path, token, Map.of("nextFollowUpAt", "2026-12-07T05:30:00Z")).getBody().path("nextFollowUpAt").asText())
                .isEqualTo("2026-12-07T05:30:00Z");
        java.util.Map<String, Object> nullDate = new java.util.HashMap<>();
        nullDate.put("nextFollowUpAt", null);
        assertThat(call(HttpMethod.PATCH, path, token, nullDate).getBody().path("nextFollowUpAt").isNull()).isFalse();
        ResponseEntity<JsonNode> cleared = call(HttpMethod.PATCH, path, token, Map.of("clearFollowUp", true));
        assertThat(cleared.getStatusCode().value()).isEqualTo(200);
        assertThat(cleared.getBody().path("nextFollowUpAt").isNull()).isTrue();
    }
}
