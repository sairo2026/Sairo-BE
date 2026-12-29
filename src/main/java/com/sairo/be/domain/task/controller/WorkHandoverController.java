package com.sairo.be.domain.task.controller;

import com.sairo.be.domain.task.dto.response.HandoverResponses.Delegations;
import com.sairo.be.domain.task.dto.response.HandoverResponses.HandoverItems;
import com.sairo.be.domain.task.dto.response.HandoverResponses.HandoverPreview;
import com.sairo.be.domain.task.dto.response.HandoverResponses.History;
import com.sairo.be.domain.task.dto.response.HandoverResponses.ReturnResult;
import com.sairo.be.domain.task.dto.response.HandoverResponses.TransferResult;
import com.sairo.be.domain.task.service.WorkHandoverService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.IdempotentRequests;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/work")
@RequiresAccess(AccessPermission.OWNER)
@Tag(name = "WORK", description = "인계 미리보기, 항목별 이관, 휴가 위임")
public class WorkHandoverController {

  private final WorkHandoverService service;

  public WorkHandoverController(WorkHandoverService service) {
    this.service = service;
  }

  @Operation(
      summary = "인계 미리보기",
      description = "구성원이 맡은 진행 중 고객·매물·업무·계약·방문 건수다. 종류마다 1,000건까지만 센다.")
  @GetMapping("/handover/preview")
  public HandoverPreview preview(
      @RequestParam Long fromMembershipId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.preview(principal, fromMembershipId);
  }

  @Operation(summary = "인계할 항목 목록", description = "targetType 하나씩 cursor로 넘겨 본다.")
  @GetMapping("/handover/items")
  public HandoverItems items(
      @RequestParam Long fromMembershipId,
      @RequestParam String targetType,
      @RequestParam(required = false) String cursor,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.items(principal, fromMembershipId, targetType, cursor, size);
  }

  @Operation(
      summary = "항목별 이관",
      description =
          "고른 항목(최대 100건)을 다른 구성원에게 넘기고 항목마다 결과를 돌려준다. 실패한 항목이 있어도 나머지는 저장된다."
              + " mode가 LEAVE면 휴가 위임으로 남아 나중에 돌려줄 수 있다. 방문은 기존 고객 링크가 끝난다.")
  @PostMapping("/handover/transfer")
  public TransferResult transfer(
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.transfer(principal, idempotencyKey, body);
  }

  @Operation(summary = "휴가 위임 목록", description = "due가 true면 돌려줄 날이 됐다. 자동으로 돌려주지 않는다.")
  @GetMapping("/handover/delegations")
  public Delegations delegations(
      @RequestParam(required = false) String status,
      @RequestParam(required = false) String cursor,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.delegations(principal, status, cursor, size);
  }

  @Operation(
      summary = "휴가 위임 돌려주기",
      description = "한 번에 100건까지 원래 담당자에게 돌린다. 그 사이 다른 사람에게 넘어간 항목은 그대로 둔다.")
  @PostMapping("/handover/delegations/{delegationId}/return")
  public ReturnResult returnDelegation(
      @PathVariable Long delegationId,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.returnDelegation(principal, delegationId, idempotencyKey);
  }

  @Operation(summary = "담당 변경 이력", description = "배정, 인계, 회수, 맡기, 공유 기록을 최근 것부터 돌려준다.")
  @GetMapping("/history")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public History history(
      @RequestParam String targetType,
      @RequestParam Long targetId,
      @RequestParam(required = false) String cursor,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.history(principal, targetType, targetId, cursor, size);
  }
}
