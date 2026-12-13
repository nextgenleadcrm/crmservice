package com.kvs.crm.campaign.upload;

import static org.assertj.core.api.Assertions.assertThat;

import com.kvs.crm.campaign.upload.PhoneNumbers.Problem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PhoneNumbersTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "9876543210", "98765 43210", "098765-43210", "+91 98765 43210", "0091 98765 43210",
            "'9876543210", "919876543210", "+919876543210", "(98765) 43210", "9876543210​"})
    void indianMobileNumbersInAnyCommonFormatBecomeE164(String raw) {
        PhoneNumbers.Result result = PhoneNumbers.normalize(raw);
        assertThat(result.valid()).as(raw).isTrue();
        assertThat(result.e164()).as(raw).isEqualTo("+919876543210");
        assertThat(result.digits()).as(raw).isEqualTo("919876543210");
    }

    @Test
    void numberWrittenInFullInScientificFormIsRead() {
        // Excel saved every digit: the mantissa carries all twelve, so nothing was lost
        assertThat(PhoneNumbers.normalize("9.19876543210E+11").e164()).isEqualTo("+919876543210");
    }

    @Test
    void numberRoundedByExcelIsRefusedNotGuessed() {
        // 9.19876E+11 is 919876000000 with zeros Excel invented: the real digits are gone
        PhoneNumbers.Result result = PhoneNumbers.normalize("9.19876E+11");
        assertThat(result.valid()).isFalse();
        assertThat(result.problem()).isEqualTo(Problem.SHORTENED_BY_SPREADSHEET);
    }

    @Test
    void notAMobileNumberIsRefused() {
        for (String raw : new String[] {"1234567890", "98765", "abc", "9876543210 ext 4", "+9", "0000000000"}) {
            PhoneNumbers.Result result = PhoneNumbers.normalize(raw);
            assertThat(result.valid()).as(raw).isFalse();
            assertThat(result.problem()).as(raw).isEqualTo(Problem.NOT_A_PHONE);
        }
    }

    @Test
    void emptyCellsAreEmpty() {
        assertThat(PhoneNumbers.normalize(null).problem()).isEqualTo(Problem.EMPTY);
        assertThat(PhoneNumbers.normalize("   ").problem()).isEqualTo(Problem.EMPTY);
        assertThat(PhoneNumbers.normalize("'").problem()).isEqualTo(Problem.EMPTY);
    }

    @Test
    void headerWordsAreNotPhoneNumbers() {
        assertThat(PhoneNumbers.looksLikePhone("Mobile")).isFalse();
        assertThat(PhoneNumbers.looksLikePhone("9876543210")).isTrue();
        assertThat(PhoneNumbers.looksLikePhone("9.19876E+11")).isTrue();
    }
}
