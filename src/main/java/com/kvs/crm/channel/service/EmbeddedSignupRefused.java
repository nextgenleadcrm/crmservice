package com.kvs.crm.channel.service;

import com.kvs.crm.web.ApiException;
import org.springframework.http.HttpStatus;

/**
 * A refusal of Embedded Signup that may carry Meta's own answer (step, code, trace ID). The controller shows it as
 * {@code {error, message, meta}}, so the admin's page can quote the trace ID to Meta support (plan 23, §9).
 */
public class EmbeddedSignupRefused extends ApiException {

    private final MetaError meta;

    public EmbeddedSignupRefused(HttpStatus status, String code, String message, MetaError meta) {
        super(status, code, message);
        this.meta = meta;
    }

    /** Meta's answer for the step that refused, or null when the refusal was ours. */
    public MetaError meta() {
        return meta;
    }
}
