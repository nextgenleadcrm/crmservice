package com.kvs.crm.channel.service;

import com.kvs.crm.channel.service.TemplateService.Template;
import com.kvs.crm.channel.service.TemplateService.UrlButton;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A link button (plan 28): checked on save, sent to Meta as a URL button, and never combined with reply buttons */
class TemplateUrlButtonTest {

    private final TemplateService service = new TemplateService(null, null, null, null, null, null);

    private static Template withLink(UrlButton button) {
        return new Template(null, "1", null, "ai_updates", "en", "MARKETING", null, "Read the update", null, List.of(),
                "DRAFT", null, true, null, List.of(), false, TemplateService.TEXT, false, null, button);
    }

    @Test
    void anHttpsLinkIsKeptWithItsTextTrimmed() {
        UrlButton saved = TemplateService.validateUrlButton(new UrlButton("  Watch  ", " https://example.com/a "), List.of(), false);

        assertThat(saved).isEqualTo(new UrlButton("Watch", "https://example.com/a"));
    }

    @Test
    void noLinkMeansNoButton() {
        assertThat(TemplateService.validateUrlButton(null, List.of(), false)).isNull();
        assertThat(TemplateService.validateUrlButton(new UrlButton(" ", " "), List.of(), false)).isNull();
    }

    @Test
    void theLinkMustBeHttpsWithoutSpacesOrVariables() {
        assertBad(new UrlButton("Watch", "http://example.com"));
        assertBad(new UrlButton("Watch", "https://example.com/{{1}}"));
        assertBad(new UrlButton("Watch", "https://exa mple.com"));
        assertBad(new UrlButton("Watch", "https://"));
        assertBad(new UrlButton("Watch", "https://example.com/" + "a".repeat(2000)));
    }

    @Test
    void theTextIsRequiredAndAtMost25Characters() {
        assertBad(new UrlButton("", "https://example.com"));
        assertBad(new UrlButton("x".repeat(26), "https://example.com"));
        assertBad(new UrlButton(null, "https://example.com"));
    }

    @Test
    void aLinkIsNotCombinedWithReplyButtonsOrTheCallButton() {
        assertThatThrownBy(() -> TemplateService.validateUrlButton(new UrlButton("Watch", "https://example.com"),
                List.of("Yes"), false)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> TemplateService.validateUrlButton(new UrlButton("Watch", "https://example.com"),
                List.of(), true)).isInstanceOf(ApiException.class);
    }

    @Test
    void theMetaComponentIsAUrlButton() {
        List<Map<String, Object>> components = service.components(withLink(new UrlButton("Watch", "https://example.com/a")));

        Map<String, Object> buttons = components.get(components.size() - 1);
        assertThat(buttons.get("type")).isEqualTo("BUTTONS");
        assertThat(buttons.get("buttons")).isEqualTo(List.of(
                Map.of("type", "URL", "text", "Watch", "url", "https://example.com/a")));
    }

    @Test
    void aTemplateWithoutALinkHasNoUrlComponent() {
        List<Map<String, Object>> components = service.components(withLink(null));

        assertThat(components).extracting(c -> c.get("type")).containsExactly("BODY");
    }

    private static void assertBad(UrlButton b) {
        assertThatThrownBy(() -> TemplateService.validateUrlButton(b, List.of(), false)).isInstanceOf(ApiException.class);
    }
}
