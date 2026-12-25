package com.kvs.crm.auth.mobile;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** The oldest version of the mobile app that may still be used, and where to get a newer one (docs/plans/32-mobile-app.md, §5.1) */
@ConfigurationProperties("crm.mobile")
public record MobileAppProperties(String minVersion, String androidStoreUrl, String iosStoreUrl) {

    public MobileAppProperties {
        minVersion = minVersion == null || minVersion.isBlank() ? "1.0.0" : minVersion.trim();
        androidStoreUrl = blankToNull(androidStoreUrl);
        iosStoreUrl = blankToNull(iosStoreUrl);
    }

    /** Null when there is no store page yet, or the platform is not known */
    public String storeUrl(String platform) {
        if ("ANDROID".equalsIgnoreCase(platform)) {
            return androidStoreUrl;
        }
        return "IOS".equalsIgnoreCase(platform) ? iosStoreUrl : null;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
