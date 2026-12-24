package com.kvs.crm.ai.knowledge;

import com.kvs.crm.ai.knowledge.KnowledgeService.Doc;
import com.kvs.crm.ai.knowledge.KnowledgeService.DocLine;
import com.kvs.crm.ai.knowledge.KnowledgeService.SaveRequest;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.UUID;

/** The agent's documents. Admins write, managers read. */
@RestController
@RequestMapping("/api/v1/ai/knowledge")
public class KnowledgeController {

    private final KnowledgeService knowledge;
    private final CurrentUser currentUser;

    public KnowledgeController(KnowledgeService knowledge, CurrentUser currentUser) {
        this.knowledge = knowledge;
        this.currentUser = currentUser;
    }

    @GetMapping
    public List<DocLine> list(Principal principal) {
        return knowledge.list(currentUser.require(principal));
    }

    @GetMapping("/{id}")
    public Doc get(@PathVariable UUID id, Principal principal) {
        return knowledge.get(currentUser.require(principal), id);
    }

    @PostMapping
    public Doc add(@RequestBody SaveRequest body, Principal principal) {
        return knowledge.add(currentUser.require(principal), body);
    }

    @PutMapping("/{id}")
    public Doc change(@PathVariable UUID id, @RequestBody SaveRequest body, Principal principal) {
        return knowledge.change(currentUser.require(principal), id, body);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id, Principal principal) {
        knowledge.delete(currentUser.require(principal), id);
        return ResponseEntity.noContent().build();
    }
}
