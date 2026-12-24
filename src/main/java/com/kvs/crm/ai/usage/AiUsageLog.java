package com.kvs.crm.ai.usage;

import com.kvs.crm.ai.provider.AiConnection;
import com.kvs.crm.ai.provider.AiRawAnswer.Usage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.UUID;

/** Writes one row per model call: counts and the outcome, never any text. A row that can't be written never fails the call. */
@Component
@Slf4j
public class AiUsageLog {

    /** Where the call came from. FLOW_STEP (phase 5) is in the table's check already. */
    public enum Mode { TEST_KEY, PLAYGROUND, DRAFT, AUTO_REPLY }

    /** Who asked, and for which lead. The lead is null outside a lead. */
    public record Call(Mode mode, UUID userId, UUID dealId) {
    }

    /** The outcome of a call that brought no answer back */
    public static final String ERROR = "ERROR";
    /** The outcome of an answer that was not used: a person took over, or the customer wrote again */
    public static final String STALE = "STALE";

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public AiUsageLog(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public void write(Call call, AiConnection connection, String outcome, Usage usage, long latencyMs) {
        try {
            jdbc.update("INSERT INTO ai_usage_log (mode, outcome, provider, model, deal_id, user_id, input_tokens, output_tokens, "
                            + "cache_write_tokens, cache_read_tokens, latency_ms, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    call.mode().name(), outcome, connection.kind().name(), connection.model(), call.dealId(), call.userId(),
                    usage.input(), usage.output(), usage.cacheWrite(), usage.cacheRead(), (int) Math.min(latencyMs, Integer.MAX_VALUE),
                    Timestamp.from(clock.instant()));
        } catch (RuntimeException e) {
            log.error("AI usage of a {} call could not be saved", call.mode(), e);
        }
    }
}
