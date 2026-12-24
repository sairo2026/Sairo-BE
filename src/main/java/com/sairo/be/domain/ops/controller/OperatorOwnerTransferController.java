package com.sairo.be.domain.ops.controller;

import com.sairo.be.domain.office.dto.response.OwnerTransferResponse;
import com.sairo.be.domain.ops.dto.response.OpsOwnerTransferListResponse;
import com.sairo.be.domain.ops.service.OperatorOwnerTransferService;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresOperatorRole;
import com.sairo.be.global.support.PageQuery;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpSession;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/ops/owner-transfers")
@RequiresAccess(AccessPermission.OPERATOR)
@Tag(name = "OPS", description = "대표 이전 목록과 최종 승인")
public class OperatorOwnerTransferController {

  private final OperatorOwnerTransferService transferService;
  private final OperatorStepUpState stepUp;

  public OperatorOwnerTransferController(
      OperatorOwnerTransferService transferService, OperatorStepUpState stepUp) {
    this.transferService = transferService;
    this.stepUp = stepUp;
  }

  @Operation(
      summary = "대표 이전 목록",
      description = "status(쉼표로 여러 값)·officeId로 거른다. status를 생략하면 운영자 최종 승인 대기 건만 수락 순으로 보인다.")
  @GetMapping
  @RequiresOperatorRole(OperatorRole.REVIEW)
  public OpsOwnerTransferListResponse list(
      @RequestParam(required = false) String status,
      @RequestParam(required = false) Long officeId,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size) {
    return transferService.list(status, officeId, PageQuery.of(page, size));
  }

  @Operation(
      summary = "대표 이전 최종 승인",
      description =
          "5분 재인증이 필요하다. 전제 조건을 다시 확인하고 기존 대표의 계정 역할을 직원(AGENT)으로, 후보를 대표로 바꾼다. 법적 자격이나 중개 권한을 이전·인증하지 않는다.")
  @PostMapping("/{transferId}/approve")
  @RequiresOperatorRole(OperatorRole.REVIEW)
  public OwnerTransferResponse approve(
      @PathVariable Long transferId,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    stepUp.require(session);
    return transferService.approve(principal.operatorId(), transferId);
  }
}
