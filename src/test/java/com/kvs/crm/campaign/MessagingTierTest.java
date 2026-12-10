package com.kvs.crm.campaign;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.campaign.service.MessagingTier;
import com.kvs.crm.campaign.service.MessagingTier.Limit;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.MetaCallException;
import com.kvs.crm.channel.service.MetaError;
import com.kvs.crm.channel.service.MetaGraph;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Messaging tier (docs/plans/17-broadcasts.md, Risks): Meta is mocked, nothing is sent and no token is used. */
class MessagingTierTest {

    static final String NUMBER = "1472233762638907";
    static final String TENANT = "tenant-under-test";

    private final MetaGraph meta = mock(MetaGraph.class);
    private final ChannelSettings settings = mock(ChannelSettings.class);
    private final Instant start = Instant.parse("2026-12-07T05:30:00Z");
    private Instant now = start;
    private final Clock clock = new Clock() {
        public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(java.time.ZoneId zone) { return this; }
        public Instant instant() { return now; }
    };
    private final MessagingTier tier = new MessagingTier(meta, settings, clock);

    private Optional<Limit> of() {
        return TenantContext.callAs(TENANT, () -> tier.of(NUMBER));
    }

    @Test
    void eachTierNameStandsForItsPeoplePerDay() {
        when(settings.accessToken(NUMBER)).thenReturn("test-token");
        for (var entry : java.util.Map.of("TIER_50", 50, "TIER_250", 250, "TIER_2K", 2_000, "TIER_10K", 10_000,
                "TIER_100K", 100_000, "TIER_UNLIMITED", Integer.MAX_VALUE).entrySet()) {
            MessagingTier fresh = new MessagingTier(meta, settings, clock);
            when(meta.messagingLimitTier(anyString(), anyString(), anyString())).thenReturn(entry.getKey());
            assertThat(TenantContext.callAs(TENANT, () -> fresh.of(NUMBER)))
                    .contains(new Limit(entry.getKey(), entry.getValue()));
        }
    }

    @Test
    void anUnknownTierNameOrNoTierMeansTheSizeLimitAloneApplies() {
        when(settings.accessToken(NUMBER)).thenReturn("test-token");
        when(meta.messagingLimitTier(anyString(), anyString(), anyString())).thenReturn("TIER_SOMETHING_NEW");
        assertThat(of()).isEmpty();

        MessagingTier other = new MessagingTier(meta, settings, clock);
        when(meta.messagingLimitTier(anyString(), anyString(), anyString())).thenReturn(null);
        assertThat(TenantContext.callAs(TENANT, () -> other.of(NUMBER))).isEmpty();
    }

    @Test
    void aNumberWithoutASavedTokenIsNotAskedAbout() {
        when(settings.accessToken(NUMBER)).thenReturn("");

        assertThat(of()).isEmpty();

        verify(meta, never()).messagingLimitTier(anyString(), anyString(), anyString());
    }

    @Test
    void theAnswerIsKeptTenMinutesThenAskedAgain() {
        when(settings.accessToken(NUMBER)).thenReturn("test-token");
        when(meta.messagingLimitTier(anyString(), anyString(), anyString())).thenReturn("TIER_250");

        assertThat(of()).contains(new Limit("TIER_250", 250));
        now = start.plus(Duration.ofMinutes(9));
        assertThat(of()).contains(new Limit("TIER_250", 250));
        verify(meta, times(1)).messagingLimitTier(anyString(), anyString(), anyString());

        when(meta.messagingLimitTier(anyString(), anyString(), anyString())).thenReturn("TIER_2K");
        now = start.plus(Duration.ofMinutes(11));
        assertThat(of()).contains(new Limit("TIER_2K", 2_000));
        verify(meta, times(2)).messagingLimitTier(anyString(), anyString(), anyString());
    }

    @Test
    void aFailureIsNotAnErrorAndIsRememberedForAMinuteOnly() {
        when(settings.accessToken(NUMBER)).thenReturn("test-token");
        when(meta.messagingLimitTier(anyString(), anyString(), anyString()))
                .thenThrow(new MetaCallException(new MetaError("broadcast.tier", null, null, null, "Could not reach Meta. Try again in a minute.")))
                .thenReturn("TIER_250");

        assertThat(of()).isEmpty();
        now = start.plus(Duration.ofSeconds(30));
        assertThat(of()).isEmpty(); // still the remembered failure: Meta is not asked again
        verify(meta, times(1)).messagingLimitTier(anyString(), anyString(), anyString());

        now = start.plus(Duration.ofSeconds(61));
        assertThat(of()).contains(new Limit("TIER_250", 250));
    }
}
