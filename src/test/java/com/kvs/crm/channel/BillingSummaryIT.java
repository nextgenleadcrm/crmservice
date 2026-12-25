package com.kvs.crm.channel;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.BillingSummaryService;
import com.kvs.crm.channel.service.BillingSummaryService.Summary;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.MetaCallException;
import com.kvs.crm.channel.service.SecretCipher;
import com.kvs.crm.routing.RoutingFixtures;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The Billing figures from Meta's analytics, read through a fake Meta server. Runs against wacrm_test and removes the number
 * row it adds. Figures are the screenshot of 25 Nov to 1 Dec 2026, in the shape Meta's analytics answer uses.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class BillingSummaryIT {

    static final String TENANT = RoutingFixtures.TENANT;
    static final String PNID = "100000000000003";
    static final String WABA = "200000000000003";

    static final String PRICING = "{\"data\":[{\"data_points\":["
            + "{\"pricing_category\":\"SERVICE\",\"volume\":19,\"cost\":0},"
            + "{\"pricing_category\":\"MARKETING\",\"volume\":0,\"cost\":0}]}]}";
    static final String CALLS = "{\"data\":[{\"data_points\":["
            + "{\"direction\":\"BUSINESS_INITIATED\",\"count\":2,\"average_duration\":12,\"cost\":0.16},"
            + "{\"direction\":\"USER_INITIATED\",\"count\":2,\"average_duration\":12,\"cost\":0}]}]}";

    @DynamicPropertySource
    static void pointMetaAtTheFake(DynamicPropertyRegistry registry) {
        registry.add("crm.whatsapp-api.base-url", () -> "http://127.0.0.1:" + FakeMeta.port());
    }

    @Autowired BillingSummaryService billing;
    @Autowired ChannelSettings settings;
    @Autowired SecretCipher cipher;
    @Autowired JdbcTemplate jdbc;

    UserRef admin;
    UserRef manager;

    @BeforeEach
    void startClean() {
        FakeMeta.reset();
        // Only one default number may exist, so the tenant's numbers are cleared first, as WhatsAppNumberIT does
        jdbc.update("DELETE FROM acmedata.whatsapp_config");
        jdbc.update("INSERT INTO acmedata.whatsapp_config (phone_number_id, waba_id, access_token_enc, is_default, updated_by) "
                + "VALUES (?, ?, ?, true, ?)", PNID, WABA, cipher.encrypt("sentinel-billing-token-4c1f"), userId("admin@test"));
        settings.invalidate();
        FakeMeta.reply("GET", "/v25.0/" + WABA + "/pricing_analytics", 200, PRICING);
        FakeMeta.reply("GET", "/v25.0/" + WABA + "/call_analytics", 200, CALLS);
        admin = new UserRef(userId("admin@test"), "ADMIN");
        manager = new UserRef(userId("manager@test"), "MANAGER");
    }

    @org.junit.jupiter.api.AfterEach
    void removeTheNumber() {
        jdbc.update("DELETE FROM acmedata.whatsapp_config WHERE phone_number_id = ?", PNID);
        FakeMeta.reset();
    }

    private UUID userId(String email) {
        return jdbc.queryForObject("SELECT id FROM common.users WHERE email = ?", UUID.class, email);
    }

    private static <T> T inTenant(Supplier<T> action) {
        return TenantContext.callAs(TENANT, action::get);
    }

    @Test
    void theMessageAndCallFiguresComeFromMetasAnswers() {
        // refresh: an earlier test may have cached the same account's answer in this JVM
        Summary s = inTenant(() -> billing.summary(admin, 7, true));

        assertThat(s.messages().volume()).isEqualTo(19);
        assertThat(s.messages().cost()).isEqualByComparingTo("0");
        assertThat(s.messages().byCategory()).extracting(BillingSummaryService.Line::name).containsExactly("SERVICE", "MARKETING");

        assertThat(s.calls().count()).isEqualTo(4);
        assertThat(s.calls().averageSeconds()).isEqualTo(12.0);
        assertThat(s.calls().cost()).isEqualByComparingTo("0.16");
        assertThat(s.calls().byDirection()).extracting(BillingSummaryService.Line::name)
                .containsExactly("BUSINESS_INITIATED", "USER_INITIATED");
        assertThat(s.cached()).isFalse();
        assertThat(s.days()).isEqualTo(7);
    }

    @Test
    void anAccountBilledThroughAPartnerShowsItsCountsWithoutCosts() {
        costRefused(2388184);

        Summary s = inTenant(() -> billing.summary(admin, 30, true));

        assertThat(s.messages().volume()).isEqualTo(19);
        assertThat(s.messages().cost()).isNull();
        assertThat(s.messages().byCategory()).allSatisfy(l -> assertThat(l.cost()).isNull());
        assertThat(s.calls().count()).isEqualTo(4);
        assertThat(s.calls().averageSeconds()).isEqualTo(12.0);
        assertThat(s.calls().cost()).isNull();
        assertThat(s.calls().byDirection()).allSatisfy(l -> assertThat(l.cost()).isNull());
    }

    @Test
    void anyOtherRefusalStaysAnErrorWithMetasExplanation() {
        costRefused(1234567);

        assertThatThrownBy(() -> inTenant(() -> billing.summary(admin, 90, true)))
                .isInstanceOfSatisfying(MetaCallException.class, e -> {
                    assertThat(e.error().code()).isEqualTo(10);
                    assertThat(e.error().detail()).startsWith("COST is not shown");
                    assertThat(e.getMessage()).doesNotContain("COST");
                });
        assertThat(FakeMeta.calls()).hasSize(1);
    }

    private static void costRefused(int subcode) {
        String refused = "{\"error\":{\"message\":\"Application does not have permission for this action\",\"code\":10,\"error_subcode\":" + subcode
                + ",\"error_user_msg\":\"COST is not shown for businesses who bill through a partner (i.e. BSP).\"}}";
        FakeMeta.replyWhenAsked("GET", "/v25.0/" + WABA + "/pricing_analytics", "COST", 400, refused);
        FakeMeta.replyWhenAsked("GET", "/v25.0/" + WABA + "/call_analytics", "COST", 400, refused);
    }

    @Test
    void aSecondReadWithinFifteenMinutesDoesNotCallMetaAgain() {
        inTenant(() -> billing.summary(admin, 7, false));
        long before = FakeMeta.calls().size();

        Summary again = inTenant(() -> billing.summary(admin, 7, false));

        assertThat(FakeMeta.calls().size()).isEqualTo(before);
        assertThat(again.cached()).isTrue();
    }

    @Test
    void refreshAsksMetaAgain() {
        inTenant(() -> billing.summary(admin, 7, false));
        long before = FakeMeta.calls().size();

        Summary fresh = inTenant(() -> billing.summary(admin, 7, true));

        assertThat(FakeMeta.calls().size()).isEqualTo(before + 2);
        assertThat(fresh.cached()).isFalse();
    }

    @Test
    void aManagerCannotReadTheFigures() {
        assertThatThrownBy(() -> inTenant(() -> billing.summary(manager, 7, false))).isInstanceOf(RuntimeException.class);
        assertThat(FakeMeta.calls()).isEmpty();
    }

    @Test
    void theOneYearRangeIsAskedForAsAWindowInsideTheLimit() {
        Summary s = inTenant(() -> billing.summary(admin, 365, true));
        assertThat(s.days()).isEqualTo(365);
        assertThat(s.from()).isAfter(s.to().minusSeconds(365L * 86_400));
    }

    @Test
    void aRangeOutsideMetasYearIsRefused() {
        assertThatThrownBy(() -> inTenant(() -> billing.summary(admin, 400, false)))
                .isInstanceOf(ApiException.class);
    }
}
