package com.kvs.crm.channel;

import com.kvs.crm.channel.service.MetaPlatformApp;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MetaPlatformAppTest {

    private static final String SECRET = "platform-secret-value-must-not-leak-7f3a";
    private static final String VERIFY = "platform-verify-value-must-not-leak-9c1b";

    @Test
    void theFeatureIsOffUntilTheAppConfigAndItsSecretAreAllSet() {
        assertThat(new MetaPlatformApp("1", "2", SECRET, VERIFY).enabled()).isTrue();
        assertThat(new MetaPlatformApp("", "2", SECRET, VERIFY).enabled()).isFalse();
        assertThat(new MetaPlatformApp("1", " ", SECRET, VERIFY).enabled()).isFalse();
        assertThat(new MetaPlatformApp("1", "2", null, VERIFY).enabled()).isFalse();
        // The verify token alone does not turn Connect on: the secret is what the code exchange needs
        assertThat(new MetaPlatformApp("1", "2", "", VERIFY).enabled()).isFalse();
    }

    @Test
    void nullsAreBlankAndValuesAreTrimmed() {
        MetaPlatformApp app = new MetaPlatformApp(null, " 2 ", null, null);
        assertThat(app.appId()).isEmpty();
        assertThat(app.configId()).isEqualTo("2");
        assertThat(app.appSecret()).isEmpty();
        assertThat(app.webhookVerifyToken()).isEmpty();
    }

    @Test
    void theSecretsNeverAppearInToString() {
        String text = new MetaPlatformApp("1", "2", SECRET, VERIFY).toString();
        assertThat(text).doesNotContain(SECRET).doesNotContain(VERIFY);
        assertThat(text).contains("appId=1").contains("configId=2");
        assertThat(new MetaPlatformApp("1", "2", "", "").toString()).contains("<unset>");
    }
}
