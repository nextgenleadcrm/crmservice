package com.kvs.crm.channel.service;

/**
 * The two kinds of Meta app a WhatsApp number can be connected through (docs/plans/23-whatsapp-embedded-signup.md, §8).
 * {@code PLATFORM} is the platform's app, connected by Embedded Signup; {@code TENANT} is the tenant's own app, typed in by hand.
 * The routing fact is {@code common.channel_number.meta_app}; the token's origin is {@code whatsapp_config.token_source}.
 */
public final class MetaAppKind {

    public static final String TENANT = "TENANT";
    public static final String PLATFORM = "PLATFORM";
    public static final String MANUAL = "MANUAL";
    public static final String EMBEDDED = "EMBEDDED";

    private MetaAppKind() {
    }
}
