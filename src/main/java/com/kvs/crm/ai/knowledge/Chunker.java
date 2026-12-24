package com.kvs.crm.ai.knowledge;

import java.util.ArrayList;
import java.util.List;

/** Cuts a document into pieces of at most {@link #MAX} characters: at paragraph ends, else at line, sentence or word ends */
final class Chunker {

    static final int MAX = 800;

    /** Where a text may be cut, the best place first, and what joins two parts that still fit in one piece */
    private enum Cut {
        PARAGRAPH("\\n\\s*\\n", "\n\n"), LINE("\n", "\n"), SENTENCE("(?<=[.!?\u0964])\\s+", " "), WORD("\\s+", " ");

        final String at;
        final String join;

        Cut(String at, String join) {
            this.at = at;
            this.join = join;
        }
    }

    private final List<String> done = new ArrayList<>();
    private final StringBuilder piece = new StringBuilder();

    private Chunker() {
    }

    static List<String> chunks(String text) {
        Chunker chunker = new Chunker();
        chunker.cut(text.replace("\r\n", "\n"), 0, "");
        chunker.close();
        return List.copyOf(chunker.done);
    }

    private void cut(String text, int level, String joinBefore) {
        String join = joinBefore;
        for (String part : text.split(Cut.values()[level].at)) {
            String clean = part.strip();
            if (clean.isEmpty()) {
                continue;
            }
            if (clean.length() <= MAX) {
                add(clean, join);
            } else if (level + 1 < Cut.values().length) {
                cut(clean, level + 1, join);
            } else {
                hardCut(clean, join);
            }
            join = Cut.values()[level].join;
        }
    }

    private void add(String part, String join) {
        if (piece.length() > 0 && piece.length() + join.length() + part.length() > MAX) {
            close();
        }
        if (piece.length() > 0) {
            piece.append(join);
        }
        piece.append(part);
    }

    /** One word longer than a piece, such as a pasted link */
    private void hardCut(String word, String join) {
        String joinBefore = join;
        for (int from = 0; from < word.length(); ) {
            int to = Math.min(from + MAX, word.length());
            if (to < word.length() && Character.isHighSurrogate(word.charAt(to - 1))) {
                to--;
            }
            add(word.substring(from, to), joinBefore);
            joinBefore = "";
            from = to;
        }
    }

    private void close() {
        if (piece.length() > 0) {
            done.add(piece.toString());
            piece.setLength(0);
        }
    }
}
