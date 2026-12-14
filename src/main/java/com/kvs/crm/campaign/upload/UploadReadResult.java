package com.kvs.crm.campaign.upload;

import java.util.List;

/**
 * What reading an upload found. When {@code error} is set, nothing else is meaningful. Column indexes are zero-based;
 * {@code phoneColumn} or {@code nameColumn} is null when the file does not say which column it is.
 */
public record UploadReadResult(
        UploadError error,
        UploadFormat format,
        List<String> sheetNames,
        String sheetName,
        List<String> columns,
        boolean hasHeader,
        Integer phoneColumn,
        Integer nameColumn,
        List<UploadRow> rows) {

    static UploadReadResult refused(UploadError error) {
        return new UploadReadResult(error, null, List.of(), null, List.of(), false, null, null, List.of());
    }

    public boolean ok() {
        return error == null;
    }

    public int count(UploadRow.State state) {
        return (int) rows.stream().filter(r -> r.state() == state).count();
    }
}
