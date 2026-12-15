package com.kvs.crm.channel.service;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The platform's Meta app, the one a tenant connects its WhatsApp number to with Embedded Signup (docs/plans/23-whatsapp-embedded-signup.md,
 * §1). Set by the operator in the environment (META_APP_ID, META_ES_CONFIG_ID, META_APP_SECRET, META_WEBHOOK_VERIFY_TOKEN), never
 * stored in a tenant schema. Blank values turn the feature off: no secret means no signature from this app is accepted.
 *
 * <p>The secrets are hidden from {@link #toString()}, so a log line or an exception that names this object never carries them.
 */
@ConfigurationProperties(prefix = "crm.meta-platform")
public record MetaPlatformApp(String appId, String configId, String appSecret, String webhookVerifyToken) {

    public MetaPlatformApp {
        appId = blankToEmpty(appId);
        configId = blankToEmpty(configId);
        appSecret = blankToEmpty(appSecret);
        webhookVerifyToken = blankToEmpty(webhookVerifyToken);
    }

    /** The Connect button is offered only when the app, its Login for Business configuration and its secret are all set. */
    public boolean enabled() {
        return !appId.isEmpty() && !configId.isEmpty() && !appSecret.isEmpty();
    }

    @Override
    public String toString() {
        return "MetaPlatformApp[appId=" + appId + ", configId=" + configId
                + ", appSecret=" + mask(appSecret) + ", webhookVerifyToken=" + mask(webhookVerifyToken) + "]";
    }

    private static String mask(String secret) {
        return secret.isEmpty() ? "<unset>" : "<hidden>";
    }

    private static String blankToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
