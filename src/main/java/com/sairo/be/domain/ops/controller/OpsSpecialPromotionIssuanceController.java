package com.sairo.be.domain.ops.controller;

import com.sairo.be.domain.ops.service.OpsSpecialPromotionIssuanceService;
import com.sairo.be.domain.ops.service.OpsSpecialPromotionIssuanceService.Action;
import com.sairo.be.domain.ops.service.OpsSpecialPromotionIssuanceService.IssuanceState;
import com.sairo.be.domain.ops.service.OpsSpecialPromotionIssuanceService.RevisionInput;
import com.sairo.be.domain.ops.service.OpsSpecialPromotionIssuanceService.RevisionView;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresOperatorRole;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/ops/special-promotion-issuance")
@RequiresAccess(AccessPermission.OPERATOR)
public class OpsSpecialPromotionIssuanceController {

  private final OpsSpecialPromotionIssuanceService service;

  public OpsSpecialPromotionIssuanceController(OpsSpecialPromotionIssuanceService service) {
    this.service = service;
  }

  @Operation(summary = "특별 무료 혜택 신규 대상 제안의 발급 중지 상태 조회")
  @GetMapping
  @RequiresOperatorRole({OperatorRole.OPS, OperatorRole.BILLING})
  public IssuanceState state(@AuthenticationPrincipal OperatorPrincipal principal) {
    return service.state(principal.operatorId());
  }

  @Operation(summary = "특별 무료 혜택 신규 대상 제안의 일시 중지·재개 제안")
  @PostMapping
  @RequiresOperatorRole(OperatorRole.OPS)
  @ResponseStatus(HttpStatus.CREATED)
  public RevisionView propose(
      @Valid @RequestBody RevisionRequest body,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return service.propose(principal.operatorId(), body.toInput(), session);
  }

  @Operation(
      summary = "특별 무료 혜택 신규 대상 제안의 일시 중지·재개 독립 승인",
      description = "5분 재인증이 필요하다. 제안자와 다른 운영자가 승인하며, 활성 대표는 본인 제안도 대표 단독 결정으로 승인할 수 있다.")
  @PostMapping("/{id}/approve")
  @RequiresOperatorRole(OperatorRole.BILLING)
  public RevisionView approve(
      @PathVariable long id,
      @Valid @RequestBody RevisionRequest body,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return service.approve(principal.operatorId(), id, body.toInput(), session);
  }

  public record RevisionRequest(
      @NotNull Action action,
      @NotNull Instant effectiveAt,
      @NotBlank @Size(max = 200) String evidenceReference,
      @Size(max = 1000) String internalDescription) {
    RevisionInput toInput() {
      return new RevisionInput(action, effectiveAt, evidenceReference, internalDescription);
    }
  }
}
