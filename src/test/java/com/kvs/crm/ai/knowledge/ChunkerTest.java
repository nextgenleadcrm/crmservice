package com.kvs.crm.ai.knowledge;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ChunkerTest {

    @Test
    void shortParagraphsStayTogetherAndLongOnesStartANewPiece() {
        assertThat(Chunker.chunks("Parking is free.\r\n\r\nOPD: 10 to 7.\n")).containsExactly("Parking is free.\n\nOPD: 10 to 7.");
        String a = "a".repeat(500);
        String b = "b".repeat(500);
        assertThat(Chunker.chunks(a + "\n\n" + b)).containsExactly(a, b);
        assertThat(Chunker.chunks(" \n ")).isEmpty();
    }

    @Test
    void aLongParagraphIsCutAtLinesThenSentencesThenWords() {
        String line = "X-ray chest: Rs 400";
        List<String> list = Chunker.chunks((line + "\n").repeat(100));
        assertThat(list).hasSizeGreaterThan(1).allSatisfy(c -> {
            assertThat(c.length()).isLessThanOrEqualTo(Chunker.MAX);
            assertThat(c.split("\n")).containsOnly(line);
        });
        assertThat(Chunker.chunks("मरीज़ से मिलने का समय शाम 4 बजे है। ".repeat(60))).hasSizeGreaterThan(1)
                .allMatch(c -> c.startsWith("मरीज़") && c.endsWith("।") && c.length() <= Chunker.MAX);
        assertThat(Chunker.chunks("word ".repeat(400))).hasSize(3).allMatch(c -> c.startsWith("word") && c.endsWith("word"));
    }

    @Test
    void nothingIsLostFromOneEndlessWord() {
        String endless = "x" + "\uD83D\uDE00".repeat(1000);
        List<String> pieces = Chunker.chunks(endless);
        assertThat(String.join("", pieces)).isEqualTo(endless);
        assertThat(pieces).allMatch(c -> !Character.isHighSurrogate(c.charAt(c.length() - 1)));
    }
}
