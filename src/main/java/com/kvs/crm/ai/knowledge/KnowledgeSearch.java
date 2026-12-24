package com.kvs.crm.ai.knowledge;

import com.kvs.crm.ai.provider.AiPrompt.Role;
import com.kvs.crm.ai.provider.AiPrompt.Turn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/** Finds the pieces of the hospital's documents that go into the prompt */
@Service
public class KnowledgeSearch {

    static final int TOP = 5;
    /** The search reads the customer's last messages, so "and on Sunday?" still finds what it is about */
    private static final int MESSAGES = 2;

    /** What was found: the texts for the prompt, and the titles of their documents */
    public record Found(List<String> texts, List<String> titles) {
        static final Found NOTHING = new Found(List.of(), List.of());
    }

    private record Piece(String title, String text) {
    }

    private final JdbcTemplate jdbc;

    public KnowledgeSearch(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param branchId the branch the customer asks about: its own documents and the ones for every branch are searched. Null when
     *                 it isn't known: only the ones for every branch.
     */
    public Found find(List<Turn> turns, UUID branchId) {
        // One row more than fits tells whether everything fits: then nothing is searched, and no wording can miss the answer
        List<Piece> all = pieces("ORDER BY d.title, d.id, c.chunk_index LIMIT " + (TOP + 1), branchId);
        if (all.size() <= TOP) {
            return found(all);
        }
        String query = SearchWords.query(question(turns));
        if (query == null) {
            return Found.NOTHING;
        }
        return found(pieces("AND c.fts @@ to_tsquery('simple', ?) ORDER BY ts_rank(c.fts, to_tsquery('simple', ?)) DESC, d.title, c.chunk_index LIMIT " + TOP,
                branchId, query, query));
    }

    private List<Piece> pieces(String rest, UUID branchId, Object... params) {
        Object[] args = new Object[params.length + 1];
        args[0] = branchId;
        System.arraycopy(params, 0, args, 1, params.length);
        return jdbc.query("SELECT d.title, c.content FROM ai_knowledge_chunk c JOIN ai_knowledge_doc d ON d.id = c.doc_id "
                + "WHERE (c.branch_id IS NULL OR c.branch_id = CAST(? AS uuid)) " + rest, (rs, i) -> new Piece(rs.getString(1), rs.getString(2)), args);
    }

    private static Found found(List<Piece> pieces) {
        return new Found(pieces.stream().map(Piece::text).toList(), pieces.stream().map(Piece::title).distinct().toList());
    }

    private static String question(List<Turn> turns) {
        List<String> asked = turns.stream().filter(t -> t.role() == Role.CUSTOMER).map(Turn::text).toList();
        // The latest first: only so many words are searched
        return asked.subList(Math.max(0, asked.size() - MESSAGES), asked.size()).stream()
                .collect(Collectors.collectingAndThen(Collectors.toList(), l -> String.join(" ", l.reversed())));
    }
}
