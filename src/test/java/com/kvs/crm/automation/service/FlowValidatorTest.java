package com.kvs.crm.automation.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.crm.automation.service.FlowValidator.Issue;
import com.kvs.crm.automation.service.FlowValidator.Node;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The save-time and activation rules of plan 16's validator, one rule per test */
class FlowValidatorTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String HELLO = "{\"en\":\"Hi\",\"hi\":\"नमस्ते\"}";

    private static Node node(String key, String type, String config) {
        try {
            return new Node(key, type, JSON.readTree(config));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** start → ask (2 buttons) → route: a valid new-lead flow */
    private static List<Node> validLeadFlow() {
        List<Node> nodes = new ArrayList<>();
        nodes.add(node("start", "start", "{\"next\":\"ask\"}"));
        nodes.add(node("ask", "send_buttons", "{\"text\":" + HELLO + ",\"buttons\":["
                + "{\"reply_id\":\"lang:en\",\"title\":{\"en\":\"English\",\"hi\":\"अंग्रेज़ी\"},\"next\":\"route\"},"
                + "{\"reply_id\":\"lang:hi\",\"title\":{\"en\":\"Hindi\",\"hi\":\"हिन्दी\"},\"next\":\"route\"}]}"));
        nodes.add(node("route", "route", "{}"));
        return nodes;
    }

    private static List<Issue> validate(String trigger, String entry, List<Node> nodes) {
        return FlowValidator.validate(trigger, JSON.createObjectNode(), entry, nodes);
    }

    private static List<String> errorCodes(List<Issue> issues) {
        return issues.stream().filter(i -> "error".equals(i.severity())).map(Issue::code).toList();
    }

    private static List<String> warningCodes(List<Issue> issues) {
        return issues.stream().filter(i -> "warning".equals(i.severity())).map(Issue::code).toList();
    }

    @Test
    void aCompleteLeadFlowHasNoErrors() {
        List<Issue> issues = validate("NEW_LEAD", "start", validLeadFlow());
        assertThat(errorCodes(issues)).isEmpty();
    }

    @Test
    void aFlowWithoutAStartIsAnError() {
        assertThat(errorCodes(validate("NEW_LEAD", null, validLeadFlow()))).containsExactly("no_entry");
    }

    @Test
    void theEntryMustBeAStartStep() {
        assertThat(errorCodes(validate("NEW_LEAD", "ask", validLeadFlow()))).contains("entry_not_start");
    }

    @Test
    void aStepPointingAtNothingIsAnError() {
        List<Node> nodes = validLeadFlow();
        nodes.set(0, node("start", "start", "{\"next\":\"nowhere\"}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).containsExactly("missing_target");
    }

    @Test
    void aButtonTitleOverTwentyCharactersIsAnError() {
        List<Node> nodes = validLeadFlow();
        nodes.set(1, node("ask", "send_buttons", "{\"text\":" + HELLO + ",\"buttons\":["
                + "{\"reply_id\":\"a\",\"title\":{\"en\":\"This title is far too long\"},\"next\":\"route\"}]}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).contains("button_title_long");
    }

    @Test
    void aMessageTakesAtMostThreeButtons() {
        List<Node> nodes = validLeadFlow();
        nodes.set(1, node("ask", "send_buttons", "{\"text\":" + HELLO + ",\"buttons\":["
                + "{\"reply_id\":\"a\",\"title\":{\"en\":\"A\"},\"next\":\"route\"},"
                + "{\"reply_id\":\"b\",\"title\":{\"en\":\"B\"},\"next\":\"route\"},"
                + "{\"reply_id\":\"c\",\"title\":{\"en\":\"C\"},\"next\":\"route\"},"
                + "{\"reply_id\":\"d\",\"title\":{\"en\":\"D\"},\"next\":\"route\"}]}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).containsExactly("button_count");
    }

    @Test
    void replyIdsMustBeUniqueWithinAMessage() {
        List<Node> nodes = validLeadFlow();
        nodes.set(1, node("ask", "send_buttons", "{\"text\":" + HELLO + ",\"buttons\":["
                + "{\"reply_id\":\"same\",\"title\":{\"en\":\"A\"},\"next\":\"route\"},"
                + "{\"reply_id\":\"same\",\"title\":{\"en\":\"B\"},\"next\":\"route\"}]}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).contains("bad_reply_id");
    }

    @Test
    void aLoopWithoutAQuestionIsAnError() {
        List<Node> nodes = List.of(
                node("start", "start", "{\"next\":\"a\"}"),
                node("a", "set_field", "{\"field\":\"lead.note\",\"next\":\"b\"}"),
                node("b", "set_field", "{\"field\":\"contact.language\",\"next\":\"a\"}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).contains("loop_without_wait");
    }

    @Test
    void aLoopThatPassesAQuestionIsFine() {
        List<Node> nodes = List.of(
                node("start", "start", "{\"next\":\"ask\"}"),
                node("ask", "send_buttons", "{\"text\":" + HELLO + ",\"buttons\":[{\"reply_id\":\"x\",\"title\":{\"en\":\"X\"},\"next\":\"start2\"}]}"),
                node("start2", "set_field", "{\"field\":\"contact.language\",\"next\":\"ask\"}"),
                node("route", "route", "{}"));
        assertThat(errorCodes(validate("MANUAL", "start", nodes))).doesNotContain("loop_without_wait");
    }

    @Test
    void aNewLeadFlowMustEndInRoute() {
        List<Node> nodes = validLeadFlow();
        nodes.set(2, node("route", "end", "{}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).containsExactly("must_route");
    }

    @Test
    void aStepNoPathReachesIsAWarning() {
        List<Node> nodes = new ArrayList<>(validLeadFlow());
        nodes.add(node("orphan", "route", "{}"));
        List<Issue> issues = validate("NEW_LEAD", "start", nodes);
        assertThat(errorCodes(issues)).isEmpty();
        assertThat(warningCodes(issues)).contains("unreachable");
    }

    @Test
    void moreStepsThanTheEngineRunsInOneGoAreAnError() {
        List<Node> nodes = new ArrayList<>();
        nodes.add(node("start", "start", "{\"next\":\"m0\"}"));
        for (int i = 0; i < 26; i++) {
            nodes.add(node("m" + i, "set_field", "{\"field\":\"lead.note\",\"next\":\"" + (i == 25 ? "route" : "m" + (i + 1)) + "\"}"));
        }
        nodes.add(node("route", "route", "{}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).contains("chain_too_long");
    }

    @Test
    void aKeywordFlowNeedsAKeyword() {
        assertThat(errorCodes(FlowValidator.validate("KEYWORD", JSON.createObjectNode(), "start", validLeadFlow())))
                .contains("no_keywords");
        assertThat(errorCodes(FlowValidator.validate("KEYWORD", node("x", "x", "{\"keywords\":[\"price\"]}").config(), "start", validLeadFlow())))
                .doesNotContain("no_keywords");
    }

    @Test
    void aConditionNeedsAKnownSubjectAndAValueToCompareWith() {
        List<Node> nodes = List.of(
                node("start", "start", "{\"next\":\"check\"}"),
                node("check", "condition", "{\"subject\":\"weather\",\"operator\":\"equals\",\"true_next\":\"route\",\"false_next\":\"route\"}"),
                node("route", "route", "{}"));
        assertThat(errorCodes(validate("MANUAL", "start", nodes))).containsExactlyInAnyOrder("bad_subject", "value_missing");
    }

    @Test
    void aHandOverNeedsAFlowToHandOverTo() {
        List<Node> nodes = List.of(
                node("start", "start", "{\"next\":\"sale\"}"),
                node("sale", "start_flow", "{}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).containsExactly("no_flow");
        nodes = List.of(
                node("start", "start", "{\"next\":\"sale\"}"),
                node("sale", "start_flow", "{\"flow\":\"11111111-1111-4111-8111-111111111111\"}"));
        // A hand-over ends the path: a new-lead flow may end in it, and it has no next step to point at
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).isEmpty();
    }

    @Test
    void aTextWithoutEnglishIsAnErrorAndAPlainTextIsFine() {
        List<Node> nodes = validLeadFlow();
        nodes.set(1, node("ask", "send_message", "{\"text\":{\"en\":\"\"},\"next\":\"route\"}"));
        List<Issue> issues = validate("NEW_LEAD", "start", nodes);
        assertThat(errorCodes(issues)).contains("text_missing");

        nodes.set(1, node("ask", "send_message", "{\"text\":\"Hello\",\"next\":\"route\"}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).doesNotContain("text_missing");
    }

    @Test
    void aPictureStepNeedsItsPictureAndAShortCaption() {
        List<Node> nodes = validLeadFlow();
        nodes.set(1, node("ask", "send_image", "{\"image_id\":\"5b8f1c3e-2d4a-4e6b-9c1d-7a2b3c4d5e6f\",\"next\":\"route\"}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).isEmpty();

        nodes.set(1, node("ask", "send_image", "{\"caption\":\"Our clinic\",\"next\":\"route\"}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).containsExactly("no_image");

        nodes.set(1, node("ask", "send_image", "{\"image_id\":\"5b8f1c3e-2d4a-4e6b-9c1d-7a2b3c4d5e6f\",\"caption\":\"" + "x".repeat(1025) + "\",\"next\":\"route\"}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).containsExactly("caption_too_long");
    }

    @Test
    void aDocumentStepNeedsItsPdfAndAButtonPictureMustBeAnUpload() {
        List<Node> nodes = validLeadFlow();
        nodes.set(1, node("ask", "send_document", "{\"document_id\":\"5b8f1c3e-2d4a-4e6b-9c1d-7a2b3c4d5e6f\",\"next\":\"route\"}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).isEmpty();

        nodes.set(1, node("ask", "send_document", "{\"caption\":\"Prices\",\"next\":\"route\"}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).containsExactly("no_document");

        nodes.set(1, node("ask", "send_buttons", "{\"text\":\"Visit?\",\"image_id\":\"nope\",\"buttons\":[{\"reply_id\":\"y\",\"title\":\"Yes\",\"next\":\"route\"}]}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).containsExactly("no_image");
    }

    @Test
    void aLinkNeedsAnHttpsUrlAndAShortButtonLabel() {
        List<Node> nodes = validLeadFlow();
        nodes.set(1, node("ask", "send_link", "{\"text\":\"Find us\",\"button_label\":\"Open map\",\"url\":\"https://maps.example.com/a\",\"next\":\"route\"}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).isEmpty();

        nodes.set(1, node("ask", "send_link", "{\"text\":\"Find us\",\"button_label\":\"Open map\",\"url\":\"http://maps.example.com\",\"next\":\"route\"}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).containsExactly("bad_url");

        nodes.set(1, node("ask", "send_link", "{\"text\":\"Find us\",\"button_label\":\"Open the map of our clinic\",\"url\":\"https://maps.example.com\",\"next\":\"route\"}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).containsExactly("label_too_long");

        // A link preview needs no button label
        nodes.set(1, node("ask", "send_link", "{\"text\":\"Find us\",\"style\":\"preview\",\"url\":\"https://maps.example.com\",\"next\":\"route\"}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).isEmpty();
    }

    /** start → ask_address (typed) → route */
    private static List<Node> collectFlow(String config) {
        List<Node> nodes = new ArrayList<>();
        nodes.add(node("start", "start", "{\"next\":\"ask_address\"}"));
        nodes.add(node("ask_address", "collect_input", config));
        nodes.add(node("route", "route", "{}"));
        return nodes;
    }

    @Test
    void aTypedAnswerStepNeedsItsQuestionAndAKnownField() {
        assertThat(errorCodes(validate("NEW_LEAD", "start",
                collectFlow("{\"text\":\"Your address?\",\"save_to\":\"lead.address\",\"min_length\":10,\"next\":\"route\"}")))).isEmpty();
        assertThat(errorCodes(validate("NEW_LEAD", "start",
                collectFlow("{\"text\":\"Size?\",\"save_to\":\"vars.size_note\",\"next\":\"route\"}")))).isEmpty();
        assertThat(errorCodes(validate("NEW_LEAD", "start",
                collectFlow("{\"save_to\":\"lead.size\",\"next\":\"route\"}")))).contains("text_missing");
        assertThat(errorCodes(validate("NEW_LEAD", "start",
                collectFlow("{\"text\":\"Size?\",\"save_to\":\"lead.product\",\"next\":\"route\"}")))).contains("bad_save_to");
        assertThat(errorCodes(validate("NEW_LEAD", "start",
                collectFlow("{\"text\":\"Size?\",\"save_to\":\"lead.size\",\"min_length\":41,\"next\":\"route\"}")))).contains("bad_min_length");
        assertThat(errorCodes(validate("NEW_LEAD", "start",
                collectFlow("{\"text\":\"Size?\",\"save_to\":\"lead.size\"}")))).contains("missing_target");
    }

    @Test
    void aTypedAnswerStepWaitsSoALoopThroughItIsAllowed() {
        List<Node> nodes = collectFlow("{\"text\":\"Size?\",\"save_to\":\"lead.size\",\"next\":\"again\"}");
        nodes.add(node("again", "send_message", "{\"text\":\"Once more\",\"next\":\"ask_address\"}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).doesNotContain("loop_without_wait");
    }

    @Test
    void theCallPermissionStepsNeedTheirQuestionAndBothAnswers() {
        List<Node> nodes = new ArrayList<>();
        nodes.add(node("start", "start", "{\"next\":\"ask_call\"}"));
        nodes.add(node("ask_call", "ask_call_permission", "{\"text\":\"May we call?\",\"next\":\"wait_call\"}"));
        nodes.add(node("wait_call", "wait_call_permission", "{\"accept_next\":\"route\",\"reject_next\":\"route\"}"));
        nodes.add(node("route", "route", "{}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).isEmpty();

        nodes.set(1, node("ask_call", "ask_call_permission", "{\"next\":\"wait_call\"}"));
        nodes.set(2, node("wait_call", "wait_call_permission", "{\"accept_next\":\"route\"}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).contains("text_missing", "missing_target");
    }

    @Test
    void theWaitForTheCallAnswerCountsAsWaitingInALoop() {
        List<Node> nodes = new ArrayList<>();
        nodes.add(node("start", "start", "{\"next\":\"ask_call\"}"));
        nodes.add(node("ask_call", "ask_call_permission", "{\"text\":\"May we call?\",\"next\":\"wait_call\"}"));
        nodes.add(node("wait_call", "wait_call_permission", "{\"accept_next\":\"route\",\"reject_next\":\"ask_call\"}"));
        nodes.add(node("route", "route", "{}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).doesNotContain("loop_without_wait");
    }

    @Test
    void aTemplateStepNeedsATemplateInEnglishOrHindi() {
        List<Node> nodes = new ArrayList<>();
        nodes.add(node("start", "start", "{\"next\":\"tpl\"}"));
        nodes.add(node("tpl", "send_template", "{\"template\":\"follow_up_checkin\",\"next\":\"route\"}"));
        nodes.add(node("route", "route", "{}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).isEmpty();

        nodes.set(1, node("tpl", "send_template", "{\"language\":\"fr\",\"next\":\"route\"}"));
        assertThat(errorCodes(validate("NEW_LEAD", "start", nodes))).contains("no_template", "bad_language");
    }

    @Test
    void aTemplateReplyFlowNeedsTheButtonItStartsOn() {
        List<Node> nodes = validLeadFlow();
        assertThat(errorCodes(FlowValidator.validate("TEMPLATE_REPLY", JSON.createObjectNode(), "start", nodes))).contains("no_buttons");
        try {
            assertThat(errorCodes(FlowValidator.validate("TEMPLATE_REPLY", JSON.readTree("{\"buttons\":[\"Book now\"]}"), "start", nodes)))
                    .doesNotContain("no_buttons");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<Issue> withAgentStep(String config) {
        List<Node> nodes = validLeadFlow();
        nodes.set(0, node("start", "start", "{\"next\":\"agent\"}"));
        nodes.add(node("agent", "ai_reply", config));
        return validate("NEW_LEAD", "start", nodes);
    }

    @Test
    void anAgentStepNeedsBothLinks() {
        assertThat(errorCodes(withAgentStep("{\"next\":\"ask\",\"handoff_next\":\"route\"}"))).isEmpty();
        assertThat(errorCodes(withAgentStep("{\"next\":\"ask\"}"))).containsExactly("missing_target");
        assertThat(errorCodes(withAgentStep("{\"handoff_next\":\"route\"}"))).containsExactly("missing_target");
    }

    @Test
    void anAgentStepAnswersOneToFiveMessages() {
        for (String turns : List.of("0", "6", "\"3\"")) {
            assertThat(errorCodes(withAgentStep("{\"maxTurns\":" + turns + ",\"next\":\"ask\",\"handoff_next\":\"route\"}"))).containsExactly("bad_max_turns");
        }
        assertThat(errorCodes(withAgentStep("{\"maxTurns\":5,\"instructions\":\"" + "x".repeat(2001) + "\",\"next\":\"ask\",\"handoff_next\":\"route\"}")))
                .containsExactly("instructions_too_long");
    }

    @Test
    void anAgentStepWaitsSoALoopThroughItIsAllowed() {
        assertThat(errorCodes(withAgentStep("{\"next\":\"agent\",\"handoff_next\":\"route\"}"))).isEmpty();
    }
}
