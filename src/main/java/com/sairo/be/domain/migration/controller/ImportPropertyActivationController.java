package com.sairo.be.domain.migration.controller;

import com.sairo.be.domain.migration.service.ImportPropertyActivationService;
import com.sairo.be.domain.migration.service.ImportPropertyActivationService.Page;
import com.sairo.be.domain.migration.service.ImportPropertyActivationService.Result;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.LaunchAccess.Feature;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresLaunchFeature;
import com.sairo.be.global.support.PageQuery;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/import-batches/{batchId}/property-activation")
public class ImportPropertyActivationController {
  private final ImportPropertyActivationService service;

  public ImportPropertyActivationController(ImportPropertyActivationService service) {
    this.service = service;
  }

  @Operation(summary = "가져온 매물의 등록 상태와 누락 항목")
  @GetMapping
  @RequiresAccess(AccessPermission.STAFF)
  public Page list(
      @PathVariable Long batchId,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.list(principal, batchId, PageQuery.of(page, size));
  }

  @Operation(
      summary = "가져온 매물 1~100건 보완과 활성화",
      description = "confirm=false로 미리 보고 true로 확정한다. 각 매물의 version을 보낸다.")
  @PostMapping
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @RequiresAccess(AccessPermission.STAFF)
  public Result activate(
      @PathVariable Long batchId,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.activate(principal, batchId, body);
  }

  @Operation(
      summary = "가져온 매물 1~100건의 보완과 활성화 되돌리기",
      description =
          "confirm=false로 미리 보고 true로 확정한다. 이 묶음에서 활성화한 뒤 고치거나 쓰지 않은 매물만"
              + " 채운 값을 비우고 초안으로 돌린다. 설정이 꺼져 있으면 404로 거절한다.")
  @PostMapping("/undo")
  @RequiresAccess(AccessPermission.STAFF)
  public Result undo(
      @PathVariable Long batchId,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.undo(principal, batchId, body);
  }
}
