package com.kvs.crm.campaign.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.MetaCallException;
import com.kvs.crm.channel.service.MetaGraph;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Meta's messaging limit of a WhatsApp number (docs/plans/17-broadcasts.md, Risks, "Messaging tier"): how many different
 * people may be messaged outside a customer-service window in 24 hours. Since October 2025 Meta sets it per business
 * portfolio, shared by every number in it. Read from Meta (GET /{phone-number-id}?fields=
 * whatsapp_business_manager_messaging_limit) and kept for ten minutes, so the wizard's preview does not call Meta on every
 * change of a filter. The tier names in {@link #PER_DAY} are Meta's as far as its docs show them (TIER_250 is the one the
 * docs print); a name not in the list counts as unknown.
 *
 * <p>When Meta can't say (no saved token, Meta not reached, a tier name this service does not know), the answer is empty
 * and the caller falls back to the size limit in {@code crm.broadcast.max-recipients}: a failed check never stops a
 * broadcast by itself. A failure is remembered for a minute, so a Meta outage does not add its timeout to every preview.
 */
@Slf4j
@Service
public class MessagingTier {

    /** A number's limit: Meta's tier name and the people per 24 hours it stands for (Integer.MAX_VALUE: unlimited) */
    public record Limit(String tier, int perDay) {
    }

    /** What each tier name of Meta allows. A name not in this list is treated as unknown. */
    static final Map<String, Integer> PER_DAY = Map.of(
            "TIER_50", 50,
            "TIER_250", 250,
            "TIER_2K", 2_000,
            "TIER_10K", 10_000,
            "TIER_100K", 100_000,
            "TIER_UNLIMITED", Integer.MAX_VALUE);

    static final Duration KEEP = Duration.ofMinutes(10);
    static final Duration KEEP_FAILURE = Duration.ofMinutes(1);

    private record Cached(Optional<Limit> limit, Instant at, Duration keep) {
    }

    private final MetaGraph meta;
    private final ChannelSettings settings;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    public MessagingTier(MetaGraph meta, ChannelSettings settings, Clock clock) {
        this.meta = meta;
        this.settings = settings;
        this.clock = clock;
    }

    /** The number's limit, or empty when it can't be known now */
    public Optional<Limit> of(String phoneNumberId) {
        if (phoneNumberId == null || phoneNumberId.isBlank()) {
            return Optional.empty();
        }
        // Per tenant: two tenants never share a number, but the key keeps one tenant's failure from hiding in another's
        String key = TenantContext.current().orElse("") + ":" + phoneNumberId;
        Instant now = clock.instant();
        Cached hit = cache.get(key);
        if (hit != null && hit.at().plus(hit.keep()).isAfter(now)) {
            return hit.limit();
        }
        Cached fresh = read(phoneNumberId, now);
        cache.put(key, fresh);
        return fresh.limit();
    }

    private Cached read(String phoneNumberId, Instant now) {
        String token = settings.accessToken(phoneNumberId);
        if (token == null || token.isBlank()) {
            return new Cached(Optional.empty(), now, KEEP_FAILURE);
        }
        try {
            String tier = meta.messagingLimitTier("broadcast.tier", token, phoneNumberId);
            Integer perDay = tier == null ? null : PER_DAY.get(tier);
            if (perDay == null) {
                log.warn("WhatsApp number {} has a messaging tier this service does not know ({}): the size limit applies", phoneNumberId, tier);
                return new Cached(Optional.empty(), now, KEEP);
            }
            return new Cached(Optional.of(new Limit(tier, perDay)), now, KEEP);
        } catch (MetaCallException e) {
            log.warn("The messaging tier of WhatsApp number {} could not be read ({}): the size limit applies", phoneNumberId, e.getMessage());
            return new Cached(Optional.empty(), now, KEEP_FAILURE);
        }
    }
}
