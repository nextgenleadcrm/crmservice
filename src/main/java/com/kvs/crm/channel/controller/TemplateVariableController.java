package com.kvs.crm.channel.controller;

import com.kvs.crm.channel.service.TemplateVariableService;
import com.kvs.crm.channel.service.TemplateVariableService.CreateBody;
import com.kvs.crm.channel.service.TemplateVariableService.Setting;
import com.kvs.crm.channel.service.TemplateVariableService.UpdateBody;
import com.kvs.crm.web.CurrentUser;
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

/**
 * The values for template variables, in Settings → Variables (docs/plans/27-template-variables.md). Managers read;
 * admins write, add and remove.
 */
@RestController
@RequestMapping("/api/v1/channel/template-variables")
public class TemplateVariableController {

    private final TemplateVariableService variables;
    private final CurrentUser currentUser;

    public TemplateVariableController(TemplateVariableService variables, CurrentUser currentUser) {
        this.variables = variables;
        this.currentUser = currentUser;
    }

    @GetMapping
    public List<Setting> list(Principal principal) {
        return variables.list(currentUser.require(principal));
    }

    @PostMapping
    public Setting create(@RequestBody CreateBody body, Principal principal) {
        return variables.create(currentUser.require(principal), body);
    }

    /** The source is the path: a lead or branch source (its fallback text), BUSINESS_NAME, or CUSTOM:key */
    @PutMapping("/{source}")
    public Setting update(@PathVariable String source, @RequestBody UpdateBody body, Principal principal) {
        return variables.update(currentUser.require(principal), source, body);
    }

    @DeleteMapping("/{source}")
    public void delete(@PathVariable String source, Principal principal) {
        variables.delete(currentUser.require(principal), source);
    }
}
