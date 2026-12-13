package com.kvs.crm.campaign.upload;

/** Internal: stops reading a file and carries the reason back to {@link UploadReader#read}. */
final class UploadRefused extends RuntimeException {

    private static final long serialVersionUID = 1L;

    final UploadError error;

    UploadRefused(UploadError error) {
        super(error.name(), null, false, false);
        this.error = error;
    }
}
