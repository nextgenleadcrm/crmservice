package com.kvs.crm.channel.service;

import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Checks Meta's X-Hub-Signature-256 over the raw request body, against each tenant's own App Secret and against the platform
 * app's (docs/plans/23-whatsapp-embedded-signup.md, §6). The answer is the set of signers: the tenant ids whose secret signed
 * the body, plus {@link #PLATFORM_SIGNER} when the platform secret did. The webhook accepts an event only when its signer is
 * the one its number uses (see {@link #signedFor}). Fails closed: a blank secret never matches, and with no match at all the
 * request is refused.
 */
@Component
public class SignatureVerifier {

    private static final String PREFIX = "sha256=";

    /**
     * The signer name for the platform app. It cannot be a tenant id (tenant ids are lower case words and digits, never a
     * `*`), so a tenant can't be mistaken for the platform.
     */
    public static final String PLATFORM_SIGNER = "*platform*";

    private final ChannelSettings settings;
    private final MetaPlatformApp platform;

    public SignatureVerifier(ChannelSettings settings, MetaPlatformApp platform) {
        this.settings = settings;
        this.platform = platform;
    }

    /**
     * Who signed this body: the tenant ids whose App Secret matches (lower case), and {@link #PLATFORM_SIGNER} when the platform
     * app's secret matches. Empty when the header is missing or malformed, or nothing matches. Every candidate is tried, none is
     * skipped once one matches: two tenants may share a Meta app.
     */
    public Set<String> tenantsSigned(byte[] rawBody, String header) {
        Set<String> signed = new LinkedHashSet<>();
        if (header == null || !header.startsWith(PREFIX) || rawBody == null) {
            return signed;
        }
        for (Map.Entry<String, String> tenant : settings.appSecrets().entrySet()) {
            if (matches(tenant.getValue(), rawBody, header)) {
                signed.add(tenant.getKey());
            }
        }
        if (!platform.appSecret().isEmpty() && matches(platform.appSecret(), rawBody, header)) {
            signed.add(PLATFORM_SIGNER);
        }
        return signed;
    }

    /**
     * True when the signer that proves an event for a number is among the signers. A number signed by the platform app
     * (metaApp PLATFORM) is accepted only on the platform signature, and a TENANT number only on its own tenant's. Neither
     * kind is accepted on the other's signature, so a tenant's own app can't inject events for a number it handed over.
     */
    public static boolean signedFor(String metaApp, String tenantId, Set<String> signers) {
        if ("PLATFORM".equals(metaApp)) {
            return signers.contains(PLATFORM_SIGNER);
        }
        return tenantId != null && signers.contains(tenantId.toLowerCase());
    }

    private static boolean matches(String secret, byte[] rawBody, String header) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String expected = PREFIX + HexFormat.of().formatHex(mac.doFinal(rawBody));
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), header.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    /**
     * Constant-time check of the hub.verify_token against every tenant's token and the platform's. The handshake only echoes a
     * challenge, so any of them is accepted. A blank token never matches.
     */
    public boolean verifyTokenMatches(String given) {
        if (given == null) {
            return false;
        }
        boolean match = false;
        for (String expected : settings.verifyTokens().values()) {
            match |= sameToken(expected, given);
        }
        if (!platform.webhookVerifyToken().isEmpty()) {
            match |= sameToken(platform.webhookVerifyToken(), given);
        }
        return match;
    }

    private static boolean sameToken(String expected, String given) {
        return !expected.isEmpty() && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
    }
}
