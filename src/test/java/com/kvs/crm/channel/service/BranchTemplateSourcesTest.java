package com.kvs.crm.channel.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The branch variables a template can fill from a lead's branch: BRANCH_ADDRESS and BRANCH_PHONE (plan 26 follow-up). */
class BranchTemplateSourcesTest {

    @Test
    void branchAddressAndPhoneAreAllowedSources() {
        assertThat(TemplateService.SOURCES).contains("BRANCH_ADDRESS", "BRANCH_PHONE");
    }

    @Test
    void theDefaultTextIsWhatTheVariableFallsBackTo() {
        assertThat(TemplateService.fallback("BRANCH_ADDRESS")).isEqualTo("our branch");
        assertThat(TemplateService.fallback("BRANCH_PHONE")).isEqualTo("our branch phone");
    }
}
