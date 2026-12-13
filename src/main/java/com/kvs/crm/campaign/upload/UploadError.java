package com.kvs.crm.campaign.upload;

/**
 * Why an upload was refused. The web app shows a message for each code (`t()` keys), so the code is the contract,
 * never the server's own text.
 */
public enum UploadError {
    /** No bytes, or no rows with any text in them */
    EMPTY,
    /** More than {@link UploadReader#MAX_BYTES} bytes */
    TOO_LARGE,
    /** Not Excel or CSV: a PDF, an image, a LibreOffice .ods, a program renamed to .csv, and so on */
    UNSUPPORTED_FORMAT,
    /** An Excel file protected by a password: we never ask for one */
    PASSWORD_PROTECTED,
    /** Damaged, or a zip bomb (it expands far beyond its size) */
    UNREADABLE,
    /** Every sheet is hidden */
    NO_VISIBLE_SHEET,
    /** More than {@link UploadReader#MAX_DATA_ROWS} data rows. The file is refused, never cut short */
    TOO_MANY_ROWS,
    /** More than {@link UploadReader#MAX_COLUMNS} columns */
    TOO_MANY_COLUMNS
}
