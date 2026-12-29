package com.sairo.be.domain.migration.controller;

import com.sairo.be.domain.migration.service.ImportPermissions;
import com.sairo.be.domain.migration.service.ImportPermissions.Result;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/import-permissions")
public class ImportPermissionController {
  public record Change(@NotNull Boolean allowed) {}

  private final ImportPermissions permissions;

  public ImportPermissionController(ImportPermissions permissions) {
    this.permissions = permissions;
  }

  @GetMapping("/me")
  @RequiresAccess(AccessPermission.STAFF)
  public Result mine(@AuthenticationPrincipal StaffPrincipal principal) {
    return permissions.mine(principal);
  }

  @GetMapping("/{membershipId}")
  @RequiresAccess(AccessPermission.OWNER)
  public Result inspect(
      @PathVariable long membershipId, @AuthenticationPrincipal StaffPrincipal principal) {
    return permissions.inspect(principal, membershipId);
  }

  @PutMapping("/{membershipId}")
  @RequiresAccess(AccessPermission.OWNER)
  public Result set(
      @PathVariable long membershipId,
      @Valid @RequestBody Change change,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return permissions.set(principal, membershipId, change.allowed());
  }
}
