package com.kvs.crm.channel.service;

import com.kvs.crm.channel.service.TemplateService.PhoneButton;
import com.kvs.crm.channel.service.TemplateService.Template;
import com.kvs.crm.channel.service.TemplateService.UrlButton;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A phone button (plan 28): checked on save, sent to Meta as a PHONE_NUMBER button, and one kind of button per template */
class TemplatePhoneButtonTest {

    private final TemplateService service = new TemplateService(null, null, null, null, null, null);

    private static Template withPhone(PhoneButton button) {
        return new Template(null, "1", null, "call_us", "en", "UTILITY", null, "Call the clinic", null, List.of(),
                "DRAFT", null, true, null, List.of(), false, TemplateService.TEXT, false, null, null, button);
    }

    @Test
    void anInternationalNumberIsKeptWithItsTextTrimmedAndSpacesDropped() {
        PhoneButton saved = TemplateService.validatePhoneButton(
                new PhoneButton("  Call us  ", " +91 98765 43210 "), List.of(), false, null);

        assertThat(saved).isEqualTo(new PhoneButton("Call us", "+919876543210"));
    }

    @Test
    void noPhoneMeansNoButton() {
        assertThat(TemplateService.validatePhoneButton(null, List.of(), false, null)).isNull();
        assertThat(TemplateService.validatePhoneButton(new PhoneButton(" ", " "), List.of(), false, null)).isNull();
    }

    @Test
    void theNumberNeedsThePlusAndCountryCode() {
        assertBad(new PhoneButton("Call us", "9876543210"));
        assertBad(new PhoneButton("Call us", "+91"));
        assertBad(new PhoneButton("Call us", "+0919876543210"));
        assertBad(new PhoneButton("Call us", "+91abc4567890"));
        assertBad(new PhoneButton("Call us", "+9198765432101234567"));
    }

    @Test
    void theTextIsRequiredAndAtMost25Characters() {
        assertBad(new PhoneButton("", "+919876543210"));
        assertBad(new PhoneButton("x".repeat(26), "+919876543210"));
        assertBad(new PhoneButton(null, "+919876543210"));
    }

    @Test
    void aPhoneButtonIsNotCombinedWithOtherKinds() {
        PhoneButton call = new PhoneButton("Call us", "+919876543210");
        assertThatThrownBy(() -> TemplateService.validatePhoneButton(call, List.of("Yes"), false, null))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> TemplateService.validatePhoneButton(call, List.of(), true, null))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> TemplateService.validatePhoneButton(call, List.of(), false,
                new UrlButton("Watch", "https://example.com"))).isInstanceOf(ApiException.class);
    }

    @Test
    void theMetaComponentIsAPhoneNumberButton() {
        List<Map<String, Object>> components = service.components(withPhone(new PhoneButton("Call us", "+919876543210")));

        Map<String, Object> buttons = components.get(components.size() - 1);
        assertThat(buttons.get("type")).isEqualTo("BUTTONS");
        assertThat(buttons.get("buttons")).isEqualTo(List.of(
                Map.of("type", "PHONE_NUMBER", "text", "Call us", "phone_number", "+919876543210")));
    }

    @Test
    void aTemplateWithoutAPhoneHasNoPhoneComponent() {
        List<Map<String, Object>> components = service.components(withPhone(null));

        assertThat(components).extracting(c -> c.get("type")).containsExactly("BODY");
    }

    private static void assertBad(PhoneButton b) {
        assertThatThrownBy(() -> TemplateService.validatePhoneButton(b, List.of(), false, null)).isInstanceOf(ApiException.class);
    }
}
