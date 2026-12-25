package com.kvs.crm.channel.service;

/**
 * What Meta said when a call failed: the step that failed, Meta's code and trace ID, and Meta's message. Never a token.
 * {@code detail} is Meta's fuller explanation (error_user_msg) when it gives one. It is for the page and is never logged.
 */
public record MetaError(String step, Integer code, Integer subcode, String fbtraceId, String message, String detail) {

    public MetaError(String step, Integer code, Integer subcode, String fbtraceId, String message) {
        this(step, code, subcode, fbtraceId, message, null);
    }
}
