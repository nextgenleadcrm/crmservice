package com.kvs.crm.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.crm.notification.service.LiveEvent;
import com.kvs.crm.notification.service.LiveHub;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Who receives which live event: the owning rep, managers in the same tenant, and nobody from another tenant */
class LiveHubTest {

    private static final String TENANT_A = "tenant-a";
    private static final String TENANT_B = "tenant-b";
    private static final UUID RAVI = UUID.fromString("a1000000-0000-4000-8000-000000000011");
    private static final UUID MEENA = UUID.fromString("a1000000-0000-4000-8000-000000000012");
    private static final UUID MANAGER = UUID.fromString("a1000000-0000-4000-8000-000000000001");

    private final LiveHub hub = new LiveHub(new ObjectMapper());

    private void connect() {
        hub.subscribe(TENANT_A, RAVI, false);
        hub.subscribe(TENANT_A, MEENA, false);
        hub.subscribe(TENANT_A, MANAGER, true);
        hub.subscribe(TENANT_B, RAVI, false); // the same person in another tenant
        hub.subscribe(TENANT_B, MANAGER, true);
    }

    @Test
    void aRepEventReachesOnlyThatRepInThatTenant() {
        connect();
        var recipients = hub.matching(LiveEvent.toRep(TENANT_A, RAVI, "lead.assigned", Map.of("dealId", UUID.randomUUID())));

        assertThat(recipients).hasSize(1);
        assertThat(recipients.get(0).userId()).isEqualTo(RAVI);
        assertThat(recipients.get(0).tenant()).isEqualTo(TENANT_A);
    }

    @Test
    void ownerAndManagersEventReachesTheOwnerAndTheTenantsManagersOnly() {
        connect();
        var recipients = hub.matching(LiveEvent.toOwnerAndManagers(TENANT_A, MEENA, "lead.message", Map.of()));

        assertThat(recipients).extracting(s -> s.userId() + "@" + s.tenant())
                .containsExactlyInAnyOrder(MEENA + "@" + TENANT_A, MANAGER + "@" + TENANT_A);
    }

    @Test
    void managerOnlyAlertSkipsReps() {
        connect();
        var recipients = hub.matching(LiveEvent.toManagers(TENANT_A, "alert.created", Map.of()));

        assertThat(recipients).hasSize(1);
        assertThat(recipients.get(0).manager()).isTrue();
        assertThat(recipients.get(0).tenant()).isEqualTo(TENANT_A);
    }

    @Test
    void onlyABrowsersStreamIsAWebStream() {
        hub.subscribe(TENANT_A, RAVI, false, false);
        hub.subscribe(TENANT_B, MEENA, false, true);
        assertThat(hub.hasWebStream(TENANT_A, RAVI)).as("only the mobile app is open").isFalse();
        assertThat(hub.hasWebStream(TENANT_A, MEENA)).as("another tenant's").isFalse();
        assertThat(hub.matching(LiveEvent.toRep(TENANT_A, RAVI, "lead.message", Map.of()))).as("the app gets its events").hasSize(1);

        hub.subscribe(TENANT_A, RAVI, false, true);
        assertThat(hub.hasWebStream(TENANT_A, RAVI)).isTrue();
    }

    @Test
    void subscribingAddsAStream() {
        var before = hub.subscriberCount();
        hub.subscribe(TENANT_A, RAVI, false);
        assertThat(hub.subscriberCount()).isEqualTo(before + 1);
    }
}
