package com.kvs.crm.campaign.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Set;

/**
 * What a broadcast does when Meta refuses one send (docs/plans/17-broadcasts.md, "Errors").
 *
 * <ul>
 *   <li>{@link Action#THROTTLE}: too fast. Wait and send the same row again; it is never marked failed for this.</li>
 *   <li>{@link Action#STOP}: the template or the number's token is broken. Every later send would fail the same way, so
 *       the whole broadcast pauses and the row stays unsent.</li>
 *   <li>{@link Action#FAIL}: this one recipient failed. {@link #retryable(Integer)} says whether "Retry failed" sends it
 *       again.</li>
 * </ul>
 */
public record SendError(Integer code, String title, Action action) {

    public enum Action { THROTTLE, STOP, FAIL }

    /** Meta's per-user marketing limit: may be sent again, but only a day later */
    public static final int MARKETING_LIMIT = 131049;

    /** Waiting this long after a marketing-limit failure before "Retry failed" sends it again */
    public static final Duration MARKETING_LIMIT_WAIT = Duration.ofHours(24);

    /** Too many messages (Meta's throughput and pair-rate limits) */
    static final Set<Integer> THROTTLED = Set.of(4, 80007, 130429, 131056);

    /** The token is expired or wrong, or the account is locked: nothing will send until an admin fixes it */
    static final Set<Integer> ACCOUNT = Set.of(190, 10, 200, 131031);

    /**
     * Failures that can succeed later: Meta's temporary errors and the marketing limit. Everything else (131026 not on
     * WhatsApp, a bad number, a blocked user) would fail the same way again.
     */
    static final Set<Integer> RETRYABLE = Set.of(1, 2, 131000, 131016, 133004, MARKETING_LIMIT);

    /** Error title on a row whose send was started but never confirmed (the service stopped mid-send) */
    public static final String NOT_CONFIRMED = "not_confirmed";

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Reads Meta's error body, {"error": {"code", "message", "error_data": {"details"}}}, and the HTTP status */
    public static SendError from(int httpStatus, String body) {
        Integer code = null;
        String title = null;
        try {
            JsonNode error = JSON.readTree(body == null || body.isBlank() ? "{}" : body).path("error");
            code = error.path("code").isInt() ? error.path("code").asInt() : null;
            String details = error.path("error_data").path("details").asText("");
            String message = error.path("message").asText("");
            title = !details.isBlank() ? details : message.isBlank() ? null : message;
        } catch (Exception e) {
            // not JSON: the HTTP status decides
        }
        return new SendError(code, clip(title), action(httpStatus, code));
    }

    static Action action(int httpStatus, Integer code) {
        if (code != null && THROTTLED.contains(code)) {
            return Action.THROTTLE;
        }
        if (httpStatus == 429) {
            return Action.THROTTLE;
        }
        if (httpStatus == 401 || (code != null && ACCOUNT.contains(code))) {
            return Action.STOP;
        }
        // 132000 to 132999: the template is paused, disabled, missing, or its variables do not match
        if (code != null && code >= 132000 && code < 133000) {
            return Action.STOP;
        }
        return Action.FAIL;
    }

    /** True when "Retry failed" may send a row that failed with this code */
    public static boolean retryable(Integer code) {
        return code != null && RETRYABLE.contains(code);
    }

    private static String clip(String s) {
        return s == null || s.length() <= 300 ? s : s.substring(0, 300);
    }
}
