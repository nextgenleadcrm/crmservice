package com.kvs.crm.ai.provider;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings of the AI calls (crm.ai). {@code anthropicBaseUrl} replaces Anthropic's address in tests only.
 */
@ConfigurationProperties("crm.ai")
public record AiProperties(@DefaultValue("30") int timeoutSeconds,
                           @DefaultValue("20") int playgroundPerMinute,
                           @DefaultValue("10") int draftPerMinute,
                           @DefaultValue("60") int draftPerTenantPerMinute,
                           @DefaultValue("20") int contextMessages,
                           @DefaultValue("30") int autoReplyPerMinute,
                           @DefaultValue("4") int autoReplyAtOnce,
                           @DefaultValue("30") int ownerRecentReplyMinutes,
                           @DefaultValue("false") boolean allowPrivateBaseUrl,
                           String anthropicBaseUrl) {
}
