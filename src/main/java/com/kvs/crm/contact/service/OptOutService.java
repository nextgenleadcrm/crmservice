package com.kvs.crm.contact.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.text.Normalizer;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Broadcast opt-out (docs/plans/17-broadcasts.md). A customer who writes STOP or बंद is left out of every later
 * broadcast; START brings them back. Only the whole message counts, so "please stop calling me at work" is not an
 * opt-out. The contact keeps getting replies from reps: opt-out covers broadcasts only.
 */
@Service
public class OptOutService {

    /** What the customer can write (or tap, on a template's quick-reply button) to stop broadcasts */
    static final Set<String> STOP_WORDS = Set.of("stop", "unsubscribe", "stop promotions", "stop messages",
            "बंद", "बंद करो", "बंद करें", "रोकें");
    /** What brings them back */
    static final Set<String> START_WORDS = Set.of("start", "subscribe", "शुरू", "शुरू करें");

    public enum Change { OPTED_OUT, OPTED_IN, NONE }

    private final JdbcTemplate jdbc;

    public OptOutService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Applies an opt-out or opt-in keyword from an inbound message. A first STOP keeps its time; START clears it.
     * Returns what changed, so the caller can note it in the conversation.
     */
    public Change onCustomerText(UUID contactId, String text, Instant at) {
        String word = normalise(text);
        if (STOP_WORDS.contains(word)) {
            int n = jdbc.update("UPDATE contacts SET opted_out_at = ?, updated_at = ? WHERE id = ? AND opted_out_at IS NULL",
                    Timestamp.from(at), Timestamp.from(at), contactId);
            return n > 0 ? Change.OPTED_OUT : Change.NONE;
        }
        if (START_WORDS.contains(word)) {
            int n = jdbc.update("UPDATE contacts SET opted_out_at = NULL, updated_at = ? WHERE id = ? AND opted_out_at IS NOT NULL",
                    Timestamp.from(at), contactId);
            return n > 0 ? Change.OPTED_IN : Change.NONE;
        }
        return Change.NONE;
    }

    /** Whether the whole message is a STOP word, which is not a question for the bot or the agent */
    public static boolean isStop(String text) {
        return STOP_WORDS.contains(normalise(text));
    }

    /** Sets or clears the opt-out by hand (a manager, when the customer asks on a call). Access is checked by the caller. */
    public void set(UUID contactId, boolean optedOut, Instant at) {
        if (optedOut) {
            jdbc.update("UPDATE contacts SET opted_out_at = COALESCE(opted_out_at, ?), updated_at = ? WHERE id = ?",
                    Timestamp.from(at), Timestamp.from(at), contactId);
        } else {
            jdbc.update("UPDATE contacts SET opted_out_at = NULL, updated_at = ? WHERE id = ?", Timestamp.from(at), contactId);
        }
    }

    /** NFC (so Devanagari compares equal whatever codepoints arrive), lower case, trimmed, without end punctuation */
    static String normalise(String text) {
        if (text == null) {
            return "";
        }
        String s = Normalizer.normalize(text, Normalizer.Form.NFC).trim().toLowerCase(Locale.ROOT);
        s = s.replaceAll("[\\s.!।]+$", "");
        return s.replaceAll("\\s+", " ");
    }
}
