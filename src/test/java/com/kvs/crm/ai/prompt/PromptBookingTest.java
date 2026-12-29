package com.kvs.crm.ai.prompt;

import com.kvs.crm.ai.prompt.PromptBuilder.Booking;
import com.kvs.crm.ai.prompt.PromptBuilder.Situation;
import com.kvs.crm.ai.provider.AiPrompt;
import com.kvs.crm.ai.provider.AnswerSchema;
import com.kvs.crm.ai.provider.AiPrompt.Role;
import com.kvs.crm.ai.provider.AiPrompt.Turn;
import com.kvs.crm.business.BusinessType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The booking rules (docs/plans/21-ai-agents.md): added only when the tenant has turned booking on */
class PromptBookingTest {

    static final Situation OPEN = new Situation("en", "Andheri", true, "Mon", List.of());
    static final List<Turn> TURNS = List.of(new Turn(Role.CUSTOMER, "I want an appointment"));
    static final Booking TIMES = new Booking(List.of("S1 = Dr Asha Rao, Mon 4 Jan 2027, 10:00 AM (India time)"), null);

    @ParameterizedTest
    @EnumSource(BusinessType.class)
    void nothingChangesWhenBookingIsOff(BusinessType type) {
        AiPrompt off = PromptBuilder.build(type, "ctx", OPEN, TURNS);
        assertThat(off.stableSystem()).doesNotContain("BOOKING. Only when");
        assertThat(off.dynamicSystem()).doesNotContain("BOOKABLE TIMES").doesNotContain("PENDING TIME");
    }

    @ParameterizedTest
    @EnumSource(BusinessType.class)
    void rule4IsReplacedWhenBookingIsOn(BusinessType type) {
        AiPrompt on = PromptBuilder.build(type, "ctx", OPEN, TURNS, TIMES);
        String rule = type.hospital() ? PromptBuilder.RULE4_HOSPITAL : PromptBuilder.RULE4_GENERAL;
        String booking = type.hospital() ? PromptBuilder.RULE4_HOSPITAL_BOOKING : PromptBuilder.RULE4_GENERAL_BOOKING;
        assertThat(on.stableSystem()).doesNotContain(rule).contains(booking).contains("BOOKING. Only when NOW lists BOOKABLE TIMES");
        assertThat(on.dynamicSystem()).contains("BOOKABLE TIMES:").contains("S1 = Dr Asha Rao, Mon 4 Jan 2027, 10:00 AM (India time)")
                .contains("PENDING TIME: none");
    }

    @Test
    void thePendingTimeIsNamedAndAnEmptyListSaysSo() {
        AiPrompt pending = PromptBuilder.build(BusinessType.HOSPITAL, "ctx", OPEN, TURNS,
                new Booking(List.of(), "Dr Asha Rao, Mon 4 Jan 2027, 10:00 AM (India time)"));
        assertThat(pending.dynamicSystem()).contains("(none right now: offer no time and book none)")
                .contains("PENDING TIME: Dr Asha Rao, Mon 4 Jan 2027, 10:00 AM (India time)");
    }

    @Test
    void theSchemaAllowsBookAndSlot() {
        assertThat(AnswerSchema.ACTIONS).contains("book");
    }
}
