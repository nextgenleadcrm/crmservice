package com.kvs.crm.channel;

import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.MetaPlatformApp;
import com.kvs.crm.channel.service.SignatureVerifier;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SignatureVerifierTest {

    private static final String SECRET = "unit-test-app-secret";
    private static final String TENANT_A = "tenant-a";
    private static final String TENANT_B = "tenant-b";

    /** Settings with one tenant's values, as the service sees them after the database is read. A blank value means none saved. */
    private static ChannelSettings settings(String appSecret, String verifyToken) {
        return settings(Map.of(TENANT_A, appSecret), Map.of(TENANT_A, verifyToken));
    }

    /** Settings for several tenants. Like the real ones, a tenant with a blank value is left out. */
    private static ChannelSettings settings(Map<String, String> appSecrets, Map<String, String> verifyTokens) {
        ChannelSettings settings = mock(ChannelSettings.class);
        when(settings.appSecrets()).thenReturn(withoutBlank(appSecrets));
        when(settings.verifyTokens()).thenReturn(withoutBlank(verifyTokens));
        return settings;
    }

    private static Map<String, String> withoutBlank(Map<String, String> values) {
        Map<String, String> kept = new LinkedHashMap<>();
        values.forEach((tenant, value) -> {
            if (!value.isBlank()) {
                kept.put(tenant, value);
            }
        });
        return kept;
    }

    /** No platform app configured: the tests of tenant secrets run as before, with nothing extra accepted. */
    private static final MetaPlatformApp NO_PLATFORM = new MetaPlatformApp("", "", "", "");
    private static final String PLATFORM_SECRET = "platform-app-secret-for-tests";
    private static final String PLATFORM_VERIFY = "platform-verify-token";

    private static SignatureVerifier verifierOf(ChannelSettings settings) {
        return new SignatureVerifier(settings, NO_PLATFORM);
    }

    private final SignatureVerifier verifier = verifierOf(settings(SECRET, "unit-verify"));

    private static boolean signedByTenantA(SignatureVerifier verifier, byte[] body, String header) {
        return verifier.tenantsSigned(body, header).contains(TENANT_A);
    }

    /** The signature computed here, independently of the code under test, from the exact bytes given */
    private static String sign(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }

    @Test
    void validSignatureOverRawBytesIsAccepted() throws Exception {
        // Non-ASCII text plus a unicode escape written as JSON (backslash-u-0041): re-serialising would change these bytes
        String json = "{\"text\":\"नमस्ते \\\\u0041\",\"from\":\"919900000001\"}";
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        assertThat(signedByTenantA(verifier, body, sign(SECRET, body))).isTrue();
    }

    @Test
    void signatureOverDifferentBytesIsRejected() throws Exception {
        byte[] signed = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        byte[] received = "{\"a\": 1}".getBytes(StandardCharsets.UTF_8); // same JSON, different bytes
        assertThat(verifier.tenantsSigned(received, sign(SECRET, signed))).isEmpty();
    }

    @Test
    void wrongSecretIsRejected() throws Exception {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        assertThat(verifier.tenantsSigned(body, sign("another-secret", body))).isEmpty();
    }

    @Test
    void missingOrMalformedHeaderIsRejected() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        assertThat(verifier.tenantsSigned(body, null)).isEmpty();
        assertThat(verifier.tenantsSigned(body, "")).isEmpty();
        assertThat(verifier.tenantsSigned(body, "md5=abcdef")).isEmpty();
    }

    @Test
    void blankAppSecretRejectsEverything() throws Exception {
        SignatureVerifier unconfigured = verifierOf(settings("", ""));
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        // Even a well-formed header is refused: blank means not configured
        assertThat(unconfigured.tenantsSigned(body, "sha256=" + "0".repeat(64))).isEmpty();
        assertThat(unconfigured.tenantsSigned(body, null)).isEmpty();
    }

    @Test
    void verifyTokenMatchesOnlyWhenConfiguredAndEqual() {
        assertThat(verifier.verifyTokenMatches("unit-verify")).isTrue();
        assertThat(verifier.verifyTokenMatches("unit-verif")).isFalse();
        assertThat(verifier.verifyTokenMatches(null)).isFalse();

        SignatureVerifier unconfigured = verifierOf(settings("x", ""));
        assertThat(unconfigured.verifyTokenMatches("")).isFalse(); // blank == blank must not pass
    }

    @Test
    void eachTenantsBodyIsSignedByItsOwnSecretOnly() throws Exception {
        SignatureVerifier two = verifierOf(settings(
                Map.of(TENANT_A, "secret-of-tenant-a-0001", TENANT_B, "secret-of-tenant-b-0002"),
                Map.of(TENANT_A, "token-of-tenant-a", TENANT_B, "token-of-tenant-b")));
        byte[] body = "{\"entry\":[]}".getBytes(StandardCharsets.UTF_8);

        assertThat(two.tenantsSigned(body, sign("secret-of-tenant-a-0001", body))).containsExactly(TENANT_A);
        assertThat(two.tenantsSigned(body, sign("secret-of-tenant-b-0002", body))).containsExactly(TENANT_B);
        assertThat(two.tenantsSigned(body, sign("secret-of-tenant-c-0003", body))).isEmpty();
        // Either tenant's verify token answers the handshake; a third one doesn't
        assertThat(two.verifyTokenMatches("token-of-tenant-a")).isTrue();
        assertThat(two.verifyTokenMatches("token-of-tenant-b")).isTrue();
        assertThat(two.verifyTokenMatches("token-of-tenant-c")).isFalse();
    }

    @Test
    void aTenantWithoutASecretIsNeverSigned() throws Exception {
        // Tenant B has not saved its app yet: only tenant A can sign
        SignatureVerifier two = verifierOf(settings(
                Map.of(TENANT_A, "secret-of-tenant-a-0001", TENANT_B, ""), Map.of(TENANT_A, "token-a-0001", TENANT_B, "")));
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);

        assertThat(two.tenantsSigned(body, sign("secret-of-tenant-a-0001", body))).containsExactly(TENANT_A);
        assertThat(two.tenantsSigned(body, sign("secret-of-tenant-b-0002", body))).isEmpty();
    }

    @Test
    void twoTenantsOnOneMetaAppAreBothSigned() throws Exception {
        SignatureVerifier shared = verifierOf(settings(
                Map.of(TENANT_A, "one-app-secret-for-both", TENANT_B, "one-app-secret-for-both"), Map.of()));
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);

        assertThat(shared.tenantsSigned(body, sign("one-app-secret-for-both", body))).containsExactlyInAnyOrder(TENANT_A, TENANT_B);
    }

    @Test
    void thePlatformSecretIsRecognisedAsThePlatformSigner() throws Exception {
        SignatureVerifier withPlatform = new SignatureVerifier(settings(SECRET, "unit-verify"),
                new MetaPlatformApp("1", "2", PLATFORM_SECRET, PLATFORM_VERIFY));
        byte[] body = "{\"entry\":[]}".getBytes(StandardCharsets.UTF_8);

        assertThat(withPlatform.tenantsSigned(body, sign(PLATFORM_SECRET, body))).containsExactly(SignatureVerifier.PLATFORM_SIGNER);
        assertThat(withPlatform.tenantsSigned(body, sign(SECRET, body))).containsExactly(TENANT_A);
    }

    @Test
    void aBlankPlatformSecretMatchesNothing() throws Exception {
        // The platform secret is blank (not configured): a signature made with an empty key must not be accepted for it
        SignatureVerifier noPlatform = new SignatureVerifier(settings(SECRET, "unit-verify"), NO_PLATFORM);
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        // An HMAC needs a non-empty key, so the test sends a well-formed header that no body could match
        assertThat(noPlatform.tenantsSigned(body, "sha256=" + "0".repeat(64))).isEmpty();
        assertThat(noPlatform.tenantsSigned(body, "sha256=" + "f".repeat(64))).isEmpty();
    }

    @Test
    void thePlatformVerifyTokenAnswersTheHandshakeOnlyWhenSet() {
        SignatureVerifier withPlatform = new SignatureVerifier(settings(SECRET, "unit-verify"),
                new MetaPlatformApp("1", "2", PLATFORM_SECRET, PLATFORM_VERIFY));
        assertThat(withPlatform.verifyTokenMatches(PLATFORM_VERIFY)).isTrue();
        assertThat(withPlatform.verifyTokenMatches("unit-verify")).isTrue();
        assertThat(withPlatform.verifyTokenMatches("platform-verify-typo")).isFalse();

        SignatureVerifier noPlatformToken = new SignatureVerifier(settings(SECRET, "unit-verify"),
                new MetaPlatformApp("1", "2", PLATFORM_SECRET, ""));
        assertThat(noPlatformToken.verifyTokenMatches("")).isFalse(); // a blank platform token never matches a blank given token
    }

    @Test
    void aPlatformNumberIsAcceptedOnlyOnThePlatformSignature() {
        Set<String> platformSigned = Set.of(SignatureVerifier.PLATFORM_SIGNER);
        Set<String> tenantSigned = Set.of(TENANT_A);

        assertThat(SignatureVerifier.signedFor("PLATFORM", TENANT_A, platformSigned)).isTrue();
        // A tenant's own app can't inject events for a number it handed over to the platform
        assertThat(SignatureVerifier.signedFor("PLATFORM", TENANT_A, tenantSigned)).isFalse();
    }

    @Test
    void aTenantNumberIsAcceptedOnlyOnItsOwnTenantSignature() {
        assertThat(SignatureVerifier.signedFor("TENANT", TENANT_A, Set.of(TENANT_A))).isTrue();
        // Another tenant's signature, or the platform's, doesn't open a tenant's own number
        assertThat(SignatureVerifier.signedFor("TENANT", TENANT_A, Set.of(TENANT_B))).isFalse();
        assertThat(SignatureVerifier.signedFor("TENANT", TENANT_A, Set.of(SignatureVerifier.PLATFORM_SIGNER))).isFalse();
        assertThat(SignatureVerifier.signedFor("TENANT", TENANT_A, Set.of())).isFalse();
    }
}
