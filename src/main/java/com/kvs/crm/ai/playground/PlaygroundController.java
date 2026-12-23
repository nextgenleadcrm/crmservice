package com.kvs.crm.ai.playground;

import com.kvs.crm.ai.playground.PlaygroundService.ChatAnswer;
import com.kvs.crm.ai.playground.PlaygroundService.ChatRequest;
import com.kvs.crm.web.CurrentUser;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseBody;

import java.security.Principal;

/**
 * The Playground call. Not a {@code @RestController} on purpose: ms-core's RequestAndRepositoryLoggingAspect writes the body of
 * every RestController call to the log, and what staff type here can be a real patient's message. AiAgentsIT checks this.
 */
@Controller
public class PlaygroundController {

    private final PlaygroundService playground;
    private final CurrentUser currentUser;

    public PlaygroundController(PlaygroundService playground, CurrentUser currentUser) {
        this.playground = playground;
        this.currentUser = currentUser;
    }

    @PostMapping("/api/v1/ai/playground")
    @ResponseBody
    public ChatAnswer chat(@RequestBody ChatRequest body, Principal principal) {
        return playground.chat(currentUser.require(principal), body);
    }
}
