package com.kvs.crm.ai.draft;

import com.kvs.crm.ai.config.AiConfigService;
import com.kvs.crm.ai.draft.DraftService.Draft;
import com.kvs.crm.web.CurrentUser;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.security.Principal;
import java.util.Map;
import java.util.UUID;

/** Draft with AI. Not a {@code @RestController}, like the Playground's: ms-core's logger writes the bodies of those when it is on. */
@Controller
public class DraftController {

    private final DraftService drafts;
    private final AiConfigService config;
    private final CurrentUser currentUser;

    public DraftController(DraftService drafts, AiConfigService config, CurrentUser currentUser) {
        this.drafts = drafts;
        this.config = config;
        this.currentUser = currentUser;
    }

    @PostMapping("/api/v1/leads/{id}/ai/draft")
    @ResponseBody
    public Draft draft(@PathVariable UUID id, Principal principal) {
        return drafts.draft(currentUser.require(principal), id);
    }

    /** Whether the web app shows the Draft button, and whether the agent answers waiting leads. Every role: a rep can't read the setup. */
    @GetMapping("/api/v1/ai/status")
    @ResponseBody
    public Map<String, Boolean> status(Principal principal) {
        currentUser.require(principal);
        return Map.of("drafts", config.isLive(), "autoReply", config.autoReplyOn());
    }
}
