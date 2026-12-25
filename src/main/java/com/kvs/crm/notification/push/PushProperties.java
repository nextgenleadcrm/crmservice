package com.kvs.crm.notification.push;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Push alerts to the mobile app (docs/plans/32-mobile-app.md, §5.3). A blank access token means push is off. The base URL changes
 * only in tests, which point it at a fake Expo server.
 *
 * @param timeoutSeconds how long one call to Expo may take to answer
 * @param atOnce         how many calls run at once: they share the job worker's threads with the replies to customers
 */
@ConfigurationProperties("crm.push")
public record PushProperties(String accessToken,
                             @DefaultValue("https://exp.host/--/api/v2/push") String baseUrl,
                             @DefaultValue("5") int timeoutSeconds,
                             @DefaultValue("2") int atOnce) {

    public PushProperties {
        accessToken = accessToken == null ? "" : accessToken.trim();
    }

    public boolean on() {
        return !accessToken.isEmpty();
    }

    @Override
    public String toString() {
        return "PushProperties[" + (on() ? "on" : "off") + ", baseUrl=" + baseUrl + "]";
    }
}
