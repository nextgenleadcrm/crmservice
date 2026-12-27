package com.kvs.crm.business;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The kind of business an account is and the word for the people it books (docs/plans/40-business-type.md). Two rows of the
 * tenant's own tenant_setting, changed by an admin. With no row the account is a hospital and its people are doctors, as before.
 */
@Service
public class BusinessSettings {

    static final String TYPE = "business_type";
    static final String WORD = "booking_word";
    /** The words an admin can choose for the people booked */
    public static final List<String> WORDS = List.of("doctor", "expert", "trainer", "stylist", "adviser", "technician");

    /** What the account is and what it calls the people it books */
    public record Profile(BusinessType type, String word) {
        /** Before an admin chooses anything */
        public static final Profile HOSPITAL = new Profile(BusinessType.HOSPITAL, "doctor");
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final Clock clock;

    public BusinessSettings(JdbcTemplate jdbc, LeadAccess access, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
    }

    /** The saved profile of this tenant, or the hospital's when nothing is saved */
    /** The text for the people the business books: the hospital's for a hospital, the other for every other kind */
    public String ask(String hospitalText, String otherText) {
        return profile().type().hospital() ? hospitalText : otherText;
    }

    public Profile profile() {
        Map<String, String> saved = new HashMap<>();
        for (String[] row : jdbc.query("SELECT name, value FROM tenant_setting WHERE name IN (?, ?)",
                (rs, i) -> new String[] {rs.getString(1), rs.getString(2)}, TYPE, WORD)) {
            saved.put(row[0], row[1]);
        }
        BusinessType type = BusinessType.ofCode(saved.get(TYPE)).orElse(BusinessType.HOSPITAL);
        String word = saved.get(WORD);
        return new Profile(type, word != null && WORDS.contains(word) ? word : type.defaultWord());
    }

    /**
     * Admins only. A null argument is left as it is; both are checked before anything is written. Returns the profile now saved.
     */
    @Transactional
    public Profile set(UserRef caller, String typeCode, String word) {
        access.requireAdmin(caller);
        if (typeCode == null && word == null) {
            throw ApiException.badRequest("business_required", "Say the kind of business (businessType) or the word (bookingWord).");
        }
        BusinessType type = null;
        if (typeCode != null) {
            type = BusinessType.ofCode(typeCode)
                    .orElseThrow(() -> ApiException.badRequest("business_type_invalid", "Choose one of the kinds of business."));
        }
        if (word != null && !WORDS.contains(word)) {
            throw ApiException.badRequest("booking_word_invalid", "Choose one of the words for the people you book.");
        }
        StringBuilder fields = new StringBuilder("{");
        if (type != null) {
            save(caller, TYPE, type.code());
            fields.append(TYPE);
        }
        if (word != null) {
            save(caller, WORD, word);
            fields.append(fields.length() > 1 ? "," : "").append(WORD);
        }
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, 'saved', ?::text[], 'ok', ?)",
                "business.profile", fields.append('}').toString(), caller.id());
        return profile();
    }

    private void save(UserRef caller, String name, String value) {
        jdbc.update("INSERT INTO tenant_setting (name, value, updated_by, updated_at) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
                name, value, caller.id(), Timestamp.from(clock.instant()));
    }
}
