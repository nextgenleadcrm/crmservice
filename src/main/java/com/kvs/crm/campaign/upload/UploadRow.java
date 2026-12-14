package com.kvs.crm.campaign.upload;

import java.util.List;

/**
 * One data row of an upload, checked. {@code phone} is E.164 only when the number is usable; {@code cells} keeps every
 * column as text for variables later (plan 26 phase 5).
 */
public record UploadRow(
        int rowNumber,
        String rawPhone,
        String phone,
        String name,
        State state,
        Reason reason,
        List<String> cells) {

    public enum State {
        /** Usable: it will be sent to, if the other checks pass */
        READY,
        /** Not a usable phone number */
        INVALID,
        /** The same number as an earlier row; the first row wins */
        DUPLICATE
    }

    /** Why a row is not READY, in plain terms for the screen ({@link #NONE} when it is) */
    public enum Reason {
        NONE,
        /** The phone cell is empty, or the file has no phone column */
        NO_PHONE,
        NOT_A_PHONE,
        /** Excel rounded the number when it saved it */
        SHORTENED_BY_SPREADSHEET,
        REPEATED
    }
}
