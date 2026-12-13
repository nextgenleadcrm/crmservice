package com.kvs.crm.campaign.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.kvs.crm.campaign.upload.UploadError;
import com.kvs.crm.web.ApiException;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The pure parts of the upload service: error codes, the CSV guard and the file name. No database. */
class BroadcastUploadServiceTest {

    @ParameterizedTest
    @EnumSource(UploadError.class)
    void everyRefusedFileHasItsOwnCodeAndStatus(UploadError error) {
        ApiException e = BroadcastUploadService.refusal(error);

        assertThat(e.code()).isNotBlank();
        assertThat(e.status()).isNotNull();
        assertThat(e.getMessage()).isNotBlank();
    }

    @Test
    void theRefusalCodesAreDistinct() {
        Set<String> codes = new HashSet<>();
        for (UploadError error : UploadError.values()) {
            codes.add(BroadcastUploadService.refusal(error).code());
        }

        assertThat(codes).hasSize(UploadError.values().length);
    }

    @Test
    void aFileOverTheLimitIsTooLargeAndNotBadRequest() {
        assertThat(BroadcastUploadService.refusal(UploadError.TOO_LARGE).code()).isEqualTo("too_large");
        assertThat(BroadcastUploadService.refusal(UploadError.TOO_LARGE).status().value()).isEqualTo(413);
    }

    @Test
    void formulaCharactersAtTheStartOfACellAreDefused() {
        assertThat(BroadcastUploadService.csvCell("=HYPERLINK(\"x\")")).isEqualTo("\"'=HYPERLINK(\"\"x\"\")\"");
        assertThat(BroadcastUploadService.csvCell("+91 12345")).isEqualTo("\"'+91 12345\"");
        assertThat(BroadcastUploadService.csvCell("-1+1")).isEqualTo("\"'-1+1\"");
        assertThat(BroadcastUploadService.csvCell("@SUM(1)")).isEqualTo("\"'@SUM(1)\"");
        assertThat(BroadcastUploadService.csvCell("\tcmd")).isEqualTo("\"'\tcmd\"");
        assertThat(BroadcastUploadService.csvCell("\rcmd")).isEqualTo("\"'\rcmd\"");
    }

    @Test
    void ordinaryCellsAreOnlyQuoted() {
        assertThat(BroadcastUploadService.csvCell("Asha Verma")).isEqualTo("\"Asha Verma\"");
        assertThat(BroadcastUploadService.csvCell("919876543210")).isEqualTo("\"919876543210\"");
        assertThat(BroadcastUploadService.csvCell(null)).isEqualTo("\"\"");
        assertThat(BroadcastUploadService.csvCell("a\"b")).isEqualTo("\"a\"\"b\"");
    }

    @Test
    void theFileNameDropsTheFolderAndIsLimited() {
        assertThat(BroadcastUploadService.fileName("C:\\Users\\me\\camp-list.xlsx")).isEqualTo("camp-list.xlsx");
        assertThat(BroadcastUploadService.fileName("/home/me/list.csv")).isEqualTo("list.csv");
        assertThat(BroadcastUploadService.fileName("  ")).isEqualTo("upload");
        assertThat(BroadcastUploadService.fileName(null)).isEqualTo("upload");
        assertThat(BroadcastUploadService.fileName("x".repeat(300) + ".csv")).hasSize(200);
    }

    @Test
    void theRetentionIsTwentyFourHours() {
        assertThat(BroadcastUploadService.RETENTION).isEqualTo(java.time.Duration.ofHours(24));
        assertThat(BroadcastUploadService.PREVIEW_ROWS).isEqualTo(20);
    }
}
