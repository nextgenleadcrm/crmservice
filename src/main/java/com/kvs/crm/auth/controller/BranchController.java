package com.kvs.crm.auth.controller;

import com.kvs.crm.auth.service.BranchService;
import com.kvs.crm.auth.service.BranchService.Branch;
import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.UUID;

/** Branches (docs/plans/10-multiple-numbers.md) and which branches a rep works at. */
@RestController
@RequestMapping("/api/v1")
public class BranchController {

    public record BranchBody(String code, String name, String address, String phone) {
    }

    public record BranchUpdateBody(String name, String address, String phone, Boolean active) {
    }

    public record RepBranchesBody(List<UUID> branchIds) {
    }

    private final BranchService branches;
    private final UserAdminService users;
    private final CurrentUser currentUser;

    public BranchController(BranchService branches, UserAdminService users, CurrentUser currentUser) {
        this.branches = branches;
        this.users = users;
        this.currentUser = currentUser;
    }

    /** The branches the caller works at. The branch switcher reads it. */
    @GetMapping("/branches")
    public List<Branch> list(Principal principal) {
        return branches.list(currentUser.require(principal));
    }

    @PostMapping("/branches")
    public Branch create(@RequestBody BranchBody body, Principal principal) {
        return branches.create(currentUser.require(principal), body.code(), body.name(), body.address(), body.phone());
    }

    @PutMapping("/branches/{id}")
    public Branch update(@PathVariable UUID id, @RequestBody BranchUpdateBody body, Principal principal) {
        return branches.update(currentUser.require(principal), id, body.name(), body.address(), body.phone(), body.active());
    }

    /** Replaces the branches a rep or manager works at. A manager can only give branches they work at. */
    @PutMapping("/routing/reps/{userId}/branches")
    public List<Branch> setRepBranches(@PathVariable UUID userId, @RequestBody RepBranchesBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        users.setBranches(caller, userId, body.branchIds());
        return branches.list(caller);
    }
}
