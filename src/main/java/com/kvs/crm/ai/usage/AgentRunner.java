package com.kvs.crm.ai.usage;

import com.kvs.crm.ai.config.AiConfigService.Ready;
import com.kvs.crm.ai.prompt.AgentAnswer;
import com.kvs.crm.ai.prompt.AnswerReader;
import com.kvs.crm.ai.provider.AiCallException;
import com.kvs.crm.ai.provider.AiGateway;
import com.kvs.crm.ai.provider.AiPrompt;
import com.kvs.crm.ai.provider.AiRawAnswer;
import com.kvs.crm.ai.provider.AiRawAnswer.Usage;
import com.kvs.crm.ai.usage.AiUsageLog.Call;
import com.kvs.crm.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.function.Predicate;

/** One question to the agent: the model call, our checks of its answer, and the usage row, which is written on a failure too. */
@Service
public class AgentRunner {

    private final AiGateway gateway;
    private final AnswerReader reader;
    private final AiUsageLog usage;

    public AgentRunner(AiGateway gateway, AnswerReader reader, AiUsageLog usage) {
        this.gateway = gateway;
        this.reader = reader;
        this.usage = usage;
    }

    /**
     * Never call it in a transaction: the model can take 30 seconds.
     *
     * @param withDisclosure the reply starts with the line that says it is automated
     */
    public AgentAnswer ask(Call call, Ready ready, AiPrompt prompt, boolean withDisclosure) {
        return ask(call, ready, prompt, withDisclosure, answer -> false).orElseThrow();
    }

    /** As above, for an answer that can come too late: tooLate is asked once the model has answered. Empty when it did. */
    public Optional<AgentAnswer> ask(Call call, Ready ready, AiPrompt prompt, boolean withDisclosure, Predicate<AgentAnswer> tooLate) {
        long start = System.nanoTime();
        AiRawAnswer raw;
        try {
            raw = gateway.generate(ready.connection(), prompt);
        } catch (AiCallException e) {
            usage.write(call, ready.connection(), AiUsageLog.ERROR, Usage.NONE, millisSince(start));
            // Never 401: the web app would take it for its own sign-in having ended
            throw new ApiException(HttpStatus.BAD_GATEWAY, e.code().id(), e.code().text());
        }
        long took = millisSince(start);
        AgentAnswer answer = reader.read(raw, ready.texts(), withDisclosure, prompt.language());
        boolean late = tooLate.test(answer);
        usage.write(call, ready.connection(), late ? AiUsageLog.STALE : answer.outcome().name(), raw.usage(), took);
        return late ? Optional.empty() : Optional.of(answer);
    }

    private static long millisSince(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }
}
