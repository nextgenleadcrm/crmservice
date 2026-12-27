package com.kvs.crm.business;

import java.util.Arrays;
import java.util.Optional;

/**
 * The kind of business an account is (docs/plans/40-business-type.md). A hospital keeps the words and the AI rules it has
 * always had; every other kind gets the general rules and the word of its booking people. The code is stored in the
 * tenant's tenant_setting (business_type); the words are the admin's own choice (booking_word).
 */
public enum BusinessType {
    HOSPITAL("hospital", "doctor"),
    SHOP("shop", "expert"),
    INSTITUTE("institute", "trainer"),
    PROPERTY("property", "adviser"),
    HOME_SERVICES("home_services", "technician"),
    OTHER("other", "expert");

    private final String code;
    private final String defaultWord;

    BusinessType(String code, String defaultWord) {
        this.code = code;
        this.defaultWord = defaultWord;
    }

    public String code() {
        return code;
    }

    /** The word for the people booked that this kind starts with, before an admin chooses another */
    public String defaultWord() {
        return defaultWord;
    }

    /** True for a hospital: its own AI rules (patients, the hospital) apply */
    public boolean hospital() {
        return this == HOSPITAL;
    }

    public static Optional<BusinessType> ofCode(String code) {
        return Arrays.stream(values()).filter(t -> t.code.equals(code)).findFirst();
    }
}
