package com.sairo.be.domain.ops.controller;

import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService.Action;
import com.sairo.be.domain.ops.service.OpsLaunchPaidPromotionPolicyService;
import com.sairo.be.domain.ops.service.OpsLaunchPaidPromotionPolicyService.ContractWithdrawal;
import com.sairo.be.domain.ops.service.OpsLaunchPaidPromotionPolicyService.Issuance;
import com.sairo.be.domain.ops.service.OpsLaunchPaidPromotionPolicyService.PolicyInput;
import com.sairo.be.domain.ops.service.OpsLaunchPaidPromotionPolicyService.PolicyList;
import com.sairo.be.domain.ops.service.OpsLaunchPaidPromotionPolicyService.PolicyView;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresOperatorRole;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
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
@RequestMapping("/api/ops/launch-paid-promotion-policies")
@RequiresAccess(AccessPermission.OPERATOR)
public class OpsLaunchPaidPromotionPolicyController {

  private final OpsLaunchPaidPromotionPolicyService service;

  public OpsLaunchPaidPromotionPolicyController(OpsLaunchPaidPromotionPolicyService service) {
    this.service = service;
  }

  @Operation(summary = "출시 유료 프로모션 정책 목록과 현재 상태 조회")
  @GetMapping
  @RequiresOperatorRole({OperatorRole.OPS, OperatorRole.BILLING})
  public PolicyList list(@AuthenticationPrincipal OperatorPrincipal principal) {
    return service.list(principal.operatorId());
  }

  @Operation(summary = "출시 유료 프로모션 정책 개정 상세 조회")
  @GetMapping("/{id}")
  @RequiresOperatorRole({OperatorRole.OPS, OperatorRole.BILLING})
  public PolicyView read(
      @PathVariable long id, @AuthenticationPrincipal OperatorPrincipal principal) {
    return service.read(principal.operatorId(), id);
  }

  @Operation(
      summary = "출시 유료 프로모션 발급 현황 조회",
      description = "확정 계약 수, 첫 결제 수, 첫 결제 대기 수와 실제 결제액·할인액·무료 개월 정상가 합계를 따로 돌려준다.")
  @GetMapping("/{id}/issuance")
  @RequiresOperatorRole({OperatorRole.OPS, OperatorRole.BILLING})
  public Issuance issuance(
      @PathVariable long id, @AuthenticationPrincipal OperatorPrincipal principal) {
    return service.issuance(principal.operatorId(), id);
  }

  @Operation(
      summary = "출시 유료 프로모션 정책 개정 제안",
      description =
          "첫 구매 동의 V2로 새 혜택을 접수할 때 무료 기간은 1개월 또는 3개월입니다. 지원하지 않는 기간은 제안·승인 시 400"
              + " UNSUPPORTED_PROMOTION_FREE_MONTHS로 거절합니다. 중지·종료는 기존 조건을 유지합니다.")
  @PostMapping
  @RequiresOperatorRole(OperatorRole.OPS)
  @ResponseStatus(HttpStatus.CREATED)
  public PolicyView propose(
      @Valid @RequestBody PolicyRequest body,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return service.propose(principal.operatorId(), body.toInput(), session);
  }

  @Operation(
      summary = "출시 유료 프로모션 정책 개정 독립 승인",
      description = "5분 재인증이 필요하다. 제안자와 다른 운영자가 승인하며, 활성 대표는 본인 제안도 대표 단독 결정으로 승인할 수 있다.")
  @PostMapping("/{id}/approve")
  @RequiresOperatorRole(OperatorRole.BILLING)
  public PolicyView approve(
      @PathVariable long id,
      @Valid @RequestBody PolicyRequest body,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return service.approve(principal.operatorId(), id, body.toInput(), session);
  }

  @Operation(
      summary = "출시 유료 프로모션 계약 철회(첫 결제 전, 운영자 결정)",
      description =
          "첫 할인 결제가 승인되지 않았고 진행 중인 결제가 없는 계약만 철회한다. 사유는 필수이며 감사 기록을 남긴다. 이미 철회한 계약은 같은 결과를 돌려준다.")
  @PostMapping("/contracts/{contractId}/withdraw")
  @RequiresOperatorRole(OperatorRole.BILLING)
  public ContractWithdrawal withdrawContract(
      @PathVariable UUID contractId,
      @Valid @RequestBody WithdrawRequest body,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return service.withdrawContract(principal.operatorId(), contractId, body.note(), session);
  }

  public record WithdrawRequest(@NotBlank @Size(max = 500) String note) {}

  public record PolicyRequest(
      @NotBlank @Size(max = 40) String programCode,
      @NotNull Action action,
      @NotNull Instant effectiveAt,
      @NotNull Instant applicationStartsAt,
      @NotNull Instant applicationEndsAt,
      @Min(1) @Max(90) int firstPaymentDiscountPercent,
      @Min(0) @Max(12) int freeMonthsAfterFirstPayment,
      @NotEmpty List<String> eligiblePlanCodes,
      @Min(1) @Max(100000) Integer capacity,
      Instant firstPaymentDeadlineAt,
      boolean excludeSpecialTargets,
      boolean publicVisible,
      @Size(max = 80) String publicTitle,
      @Size(max = 500) String publicDescription,
      @Size(max = 1000) String internalDescription,
      @NotBlank @Size(max = 200) String evidenceReference) {
    PolicyInput toInput() {
      return new PolicyInput(
          programCode,
          action,
          effectiveAt,
          applicationStartsAt,
          applicationEndsAt,
          firstPaymentDiscountPercent,
          freeMonthsAfterFirstPayment,
          eligiblePlanCodes,
          capacity,
          firstPaymentDeadlineAt,
          excludeSpecialTargets,
          publicVisible,
          publicTitle,
          publicDescription,
          internalDescription,
          evidenceReference);
    }
  }
}
