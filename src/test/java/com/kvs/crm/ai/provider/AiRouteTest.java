package com.kvs.crm.ai.provider;

import com.kvs.crm.ai.provider.AiProviderKind.IndiaRoute;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;

import static org.assertj.core.api.Assertions.assertThat;

/** Which routes may be confirmed as processing in India, and which addresses a tenant may name */
class AiRouteTest {

    static final BaseUrlGuard GUARD = new BaseUrlGuard(new AiProperties(30, 20, 10, 60, 20, 30, 4, 30, false, null));

    @Test
    void onlyTheDocumentedRoutesCountAsIndia() {
        assertThat(AiProviderKind.BEDROCK.indiaRoute(null, "in.anthropic.claude-haiku-5-5")).isEqualTo(IndiaRoute.SUPPORTED);
        assertThat(AiProviderKind.BEDROCK.indiaRoute(null, "global.anthropic.claude-haiku-5-5")).isEqualTo(IndiaRoute.NOT_AVAILABLE);
        assertThat(AiProviderKind.BEDROCK.indiaRoute(null, "anthropic.claude-haiku-5-5")).isEqualTo(IndiaRoute.NOT_AVAILABLE);
        assertThat(AiProviderKind.ANTHROPIC.indiaRoute(null, "claude-haiku-5-5")).isEqualTo(IndiaRoute.NOT_AVAILABLE);
        assertThat(AiProviderKind.OPENAI.indiaRoute(null, "gpt-6-luna")).isEqualTo(IndiaRoute.NOT_AVAILABLE);
        assertThat(AiProviderKind.OPENAI.indiaRoute("https://in.api.openai.com/v1", "gpt-6-luna")).isEqualTo(IndiaRoute.SUPPORTED);
        assertThat(AiProviderKind.OPENAI.indiaRoute("https://in.api.openai.com/v1", "gpt-6-sol")).isEqualTo(IndiaRoute.NOT_AVAILABLE);
        assertThat(AiProviderKind.GEMINI.indiaRoute(null, "gemini-3.5-flash-lite")).isEqualTo(IndiaRoute.NOT_AVAILABLE);
        assertThat(AiProviderKind.OPENAI_COMPATIBLE.indiaRoute(AiProviderKind.GEMINI_URL, "m")).isEqualTo(IndiaRoute.NOT_AVAILABLE);
        assertThat(AiProviderKind.OPENAI_COMPATIBLE.indiaRoute("https://ai.example.in/v1", "m")).isEqualTo(IndiaRoute.ADMIN_ATTESTS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://8.8.8.8/v1", "https://127.0.0.1/v1", "https://10.0.0.5/v1", "https://192.168.1.4", "https://172.16.0.1",
            "https://169.254.169.254/latest", "https://100.64.0.1", "https://[::1]/v1", "https://[fd00::1]/v1", "https://[::ffff:10.0.0.1]/v1",
            "https://0.0.0.0", "https://localhost/v1", "https://user:pass@8.8.8.8/v1", "https://8.8.8.8/v1?x=1", "file:///etc/passwd", "nonsense", "a b"})
    void anAddressInsideOurNetworkOrNotPlainHttpsIsRefused(String url) {
        assertThat(GUARD.allowed(url)).isFalse();
    }

    @Test
    void aPublicHttpsAddressIsAllowed() throws Exception {
        assertThat(GUARD.allowed("https://8.8.8.8/v1")).isTrue();
        assertThat(BaseUrlGuard.isPublic(InetAddress.getByName("2001:4860:4860::8888"))).isTrue();
    }
}
