package com.kvs.crm.ai.draft;

import com.kvs.crm.ai.draft.LeadConversation.Stored;
import com.kvs.crm.ai.provider.AiPrompt.Role;
import com.kvs.crm.ai.provider.AiPrompt.Turn;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What the model may see of a lead's conversation */
class LeadConversationTest {

    private static Stored says(String who, String text) {
        return new Stored(who, "text", text);
    }

    private static List<Turn> turns(Stored... messages) {
        return LeadConversation.turns(List.of(messages), Arrays.asList("Ravi", null), "+919900000731");
    }

    private static String only(String text) {
        return turns(says("customer", text)).get(0).text();
    }

    @Test
    void everyoneButTheCustomerIsTheAgent() {
        assertThat(turns(says("customer", "Hi"), says("bot", "Hello"), says("agent", "Yes?"), says("phone_app", "Tell me"), says("customer", "Timings?")))
                .extracting(Turn::role).containsExactly(Role.CUSTOMER, Role.AGENT, Role.AGENT, Role.AGENT, Role.CUSTOMER);
    }

    @Test
    void theBotsClosingLinesAreNotAnAnswerButARepsReplyIs() {
        assertThat(turns(says("customer", "Timings?"), says("bot", "We will call you"))).extracting(Turn::text).containsExactly("Timings?");
        assertThatThrownBy(() -> turns(says("customer", "Timings?"), says("agent", "9 to 5"))).hasMessageContaining("since the last reply");
        assertThatThrownBy(() -> turns(says("customer", "Timings?"), says("agent", "9 to 5"), says("bot", "Bye")))
                .isInstanceOf(ApiException.class).hasMessageContaining("since the last reply");
        assertThatThrownBy(() -> turns(says("agent", "Hello"))).hasMessageContaining("not written anything");
        assertThatThrownBy(LeadConversationTest::turns).hasMessageContaining("not written anything");
    }

    @Test
    void namesAndTheNumberAreTakenOut() {
        assertThat(only("I am RAVI, call 99000 00731 or +91 9900000731 or 09900000731"))
                .isEqualTo("I am [removed], call [removed] or [removed] or [removed]");
        assertThat(only("Is Dr Ravindra in?")).isEqualTo("Is Dr Ravindra in?");
        assertThat(LeadConversation.turns(List.of(says("customer", "मैं रवि हूँ")), List.of("रवि"), null).get(0).text()).isEqualTo("मैं [removed] हूँ");
        // A name with characters that mean something in a pattern
        assertThat(LeadConversation.turns(List.of(says("customer", "A. (Mina) here")), List.of("A. (Mina)"), null).get(0).text()).isEqualTo("[removed] here");
    }

    @Test
    void aFileIsAPlaceholderWithItsCaption() {
        assertThat(turns(new Stored("customer", "image", "my report")).get(0).text()).isEqualTo("[image] my report");
        assertThat(turns(new Stored("customer", "audio", null)).get(0).text()).isEqualTo("[audio]");
        assertThat(turns(new Stored("customer", "interactive", "Cardiology")).get(0).text()).isEqualTo("Cardiology");
        assertThat(only(null)).isEqualTo("[message]");
        assertThat(only("x".repeat(5000))).hasSize(LeadConversation.MAX_CHARS);
    }
}
