package com.kvs.crm.ai.knowledge;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SearchWordsTest {

    private static List<String> words(String question) {
        return List.of(SearchWords.query(question).split(" \\| "));
    }

    @Test
    void anyWordCountsExceptTheCommonOnes() {
        assertThat(words("Do you take Star Health?")).containsExactly("take:*", "star:*", "health:*");
        assertThat(words("Is there an MRI?")).containsExactly("mri:*");
        assertThat(SearchWords.query("Hi, how are you? [image] [removed]")).isNull();
        // Nothing the customer types is an operator
        assertThat(words("knee' & !(pain):* | \\")).containsExactly("knee:*", "pain:*");
    }

    @Test
    void aHospitalWordAlsoSearchesItsOtherForms() {
        assertThat(words("What are the fees?")).contains("fee:*", "charge:*", "फीस:*");
        assertThat(words("मिलने का समय क्या है?")).contains("visiting:*", "timing:*", "समय:*").doesNotContain("का", "है");
        assertThat(words("Hospital kahan hai")).contains("address:*");
    }
}
