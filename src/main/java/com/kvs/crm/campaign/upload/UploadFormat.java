package com.kvs.crm.campaign.upload;

/** The file types an upload may be, decided from the bytes (see {@link UploadSniffer}) */
public enum UploadFormat {
    /** Excel 2007 and later, and .xlsm */
    XLSX,
    /** Excel 97 to 2003 */
    XLS,
    /** Comma, semicolon or tab separated text (UTF-8, UTF-8 with BOM, UTF-16 with BOM, or Windows-1252) */
    CSV
}
