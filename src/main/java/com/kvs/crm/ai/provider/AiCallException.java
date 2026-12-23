package com.kvs.crm.ai.provider;

/**
 * A model call that failed. The code is the one the web app translates. The provider's own words are never put in the message:
 * they can hold part of the key or of the prompt.
 */
public class AiCallException extends RuntimeException {

    public enum Code {
        INVALID_KEY("invalid_key", "The provider refused this key."),
        MODEL_NOT_FOUND("model_not_found", "The provider doesn't have this model, or this key may not use it."),
        RATE_LIMITED("rate_limited", "The provider is limiting requests, or the account has no credit left. Try again later."),
        TIMEOUT("ai_timeout", "The provider did not answer in time."),
        BAD_REQUEST("ai_bad_request", "The provider refused the request. Check the model and the base URL."),
        UNAVAILABLE("ai_unavailable", "The provider could not be reached.");

        private final String id;
        private final String text;

        Code(String id, String text) {
            this.id = id;
            this.text = text;
        }

        public String id() {
            return id;
        }

        public String text() {
            return text;
        }
    }

    private final Code code;

    public AiCallException(Code code, String detail) {
        super(code.id + (detail == null ? "" : ": " + detail));
        this.code = code;
    }

    public Code code() {
        return code;
    }

    /** The code for a provider's HTTP status */
    static Code ofStatus(int status) {
        return switch (status) {
            case 401, 403 -> Code.INVALID_KEY;
            case 404 -> Code.MODEL_NOT_FOUND;
            case 402, 429 -> Code.RATE_LIMITED;
            case 408, 504 -> Code.TIMEOUT;
            default -> status >= 500 ? Code.UNAVAILABLE : Code.BAD_REQUEST;
        };
    }
}
