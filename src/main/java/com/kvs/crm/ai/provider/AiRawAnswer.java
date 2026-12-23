package com.kvs.crm.ai.provider;

/** What a provider returned, before our own checks. The text is the JSON the scaffold asks for, when the call ended normally. */
public record AiRawAnswer(Stop stop, String text, Usage usage) {

    public enum Stop {
        /** The model finished */
        DONE,
        /** The provider's safety system declined */
        REFUSED,
        /** Cut off at the token limit, or stopped in a way that leaves no usable answer */
        INCOMPLETE
    }

    /** {@code input} leaves out the cached tokens, on every provider */
    public record Usage(long input, long output, long cacheWrite, long cacheRead) {
        public static final Usage NONE = new Usage(0, 0, 0, 0);
    }

    @Override
    public String toString() {
        return "AiRawAnswer[stop=" + stop + ", usage=" + usage + "]";
    }
}
