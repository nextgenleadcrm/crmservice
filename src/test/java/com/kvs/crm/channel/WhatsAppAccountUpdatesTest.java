package com.kvs.crm.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.crm.channel.service.WhatsAppAccountUpdates;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WhatsAppAccountUpdatesTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final WhatsAppAccountUpdates updates = new WhatsAppAccountUpdates(jdbc, events);
    private final ObjectMapper json = new ObjectMapper();

    private com.fasterxml.jackson.databind.JsonNode value(String body) throws Exception {
        return json.readTree(body);
    }

    @Test
    void aRemovedAppMarksThePlatformNumbersOfThatAccountAndAlertsOnce() throws Exception {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(2);

        int marked = updates.apply("acme", value("{\"event\":\"PARTNER_REMOVED\",\"waba_info\":{\"waba_id\":\"200\"}}"), "entry-id");

        assertThat(marked).isEqualTo(2);
        // The WABA comes from waba_info, and the update touches only EMBEDDED numbers of it
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("token_source = 'EMBEDDED'"),
                org.mockito.ArgumentMatchers.eq("partner_removed"), org.mockito.ArgumentMatchers.eq("200"));
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("INSERT INTO alert"), any(Object[].class));
        verify(events).publishEvent(any(Object.class));
    }

    @Test
    void anUninstalledAppIsHandledLikeARemovedOne() throws Exception {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        assertThat(updates.apply("acme", value("{\"event\":\"PARTNER_APP_UNINSTALLED\"}"), "200")).isEqualTo(1);
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("disconnected_at = now()"),
                org.mockito.ArgumentMatchers.eq("partner_app_uninstalled"), org.mockito.ArgumentMatchers.eq("200"));
    }

    @Test
    void anAddedPartnerIsOnlyLogged() throws Exception {
        assertThat(updates.apply("acme", value("{\"event\":\"PARTNER_ADDED\",\"waba_info\":{\"waba_id\":\"200\"}}"), "200")).isZero();
        verify(jdbc, never()).update(anyString(), any(Object[].class));
        verify(events, never()).publishEvent(any(Object.class));
    }

    @Test
    void aRemovalThatMarksNothingRaisesNoAlert() throws Exception {
        // Already disconnected, or no EMBEDDED number on that account: nothing newly marked, so no alert
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);
        assertThat(updates.apply("acme", value("{\"event\":\"PARTNER_REMOVED\",\"waba_info\":{\"waba_id\":\"200\"}}"), "200")).isZero();
        verify(jdbc, never()).update(org.mockito.ArgumentMatchers.contains("INSERT INTO alert"), any(Object[].class));
    }
}
