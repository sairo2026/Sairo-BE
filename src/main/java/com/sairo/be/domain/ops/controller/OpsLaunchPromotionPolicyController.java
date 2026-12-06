package com.sairo.be.domain.ops.controller;

import com.sairo.be.domain.billing.service.LaunchPromotionPolicyService.Action;
import com.sairo.be.domain.ops.service.OpsLaunchPromotionPolicyService;
import com.sairo.be.domain.ops.service.OpsLaunchPromotionPolicyService.PolicyInput;
import com.sairo.be.domain.ops.service.OpsLaunchPromotionPolicyService.PolicyList;
import com.sairo.be.domain.ops.service.OpsLaunchPromotionPolicyService.PolicyView;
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
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.time.LocalDate;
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
@RequestMapping("/api/ops/launch-promotion-policies")
@RequiresAccess(AccessPermission.OPERATOR)
public class OpsLaunchPromotionPolicyController {

  private final OpsLaunchPromotionPolicyService service;

  public OpsLaunchPromotionPolicyController(OpsLaunchPromotionPolicyService service) {
    this.service = service;
  }

  @Operation(summary = "출시 프로모션 정책 목록 조회")
  @GetMapping
  @RequiresOperatorRole({OperatorRole.OPS, OperatorRole.BILLING})
  public PolicyList list(@AuthenticationPrincipal OperatorPrincipal principal) {
    return service.list(principal.operatorId());
  }

  @Operation(summary = "출시 프로모션 정책 상세 조회")
  @GetMapping("/{id}")
  @RequiresOperatorRole({OperatorRole.OPS, OperatorRole.BILLING})
  public PolicyView read(
      @PathVariable long id, @AuthenticationPrincipal OperatorPrincipal principal) {
    return service.read(principal.operatorId(), id);
  }

  @Operation(
      summary = "출시 프로모션 정책의 발급 현황 조회",
      description = "승인된 개정 아래 기록된 사무소 수, 활성화 수, 무료 이용권 발급 수와 남은 정원을 돌려준다.")
  @GetMapping("/{id}/issuance")
  @RequiresOperatorRole({OperatorRole.OPS, OperatorRole.BILLING})
  public OpsLaunchPromotionPolicyService.Issuance issuance(
      @PathVariable long id, @AuthenticationPrincipal OperatorPrincipal principal) {
    return service.issuance(principal.operatorId(), id);
  }

  @Operation(summary = "출시 프로모션 정책 제안", description = "승인 전에는 효력이 없어 재인증 없이 제안한다.")
  @PostMapping
  @RequiresOperatorRole(OperatorRole.OPS)
  @ResponseStatus(HttpStatus.CREATED)
  public PolicyView propose(
      @Valid @RequestBody PolicyRequest body,
      @AuthenticationPrincipal OperatorPrincipal principal) {
    return service.propose(principal.operatorId(), body.toInput());
  }

  @Operation(
      summary = "출시 프로모션 정책 독립 승인",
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

  public record PolicyRequest(
      @NotNull Action action,
      @NotNull Instant effectiveAt,
      @NotNull LocalDate joinedFrom,
      @NotNull LocalDate joinedThrough,
      @Min(1) @Max(120) int freeCalendarMonths,
      @NotBlank @Size(max = 200) String evidenceReference,
      @Size(max = 80) String publicTitle,
      @Size(max = 500) String publicDescription,
      @Size(max = 1000) String internalDescription,
      @Min(1) @Max(100000) Integer capacity) {
    PolicyInput toInput() {
      return new PolicyInput(
          action,
          effectiveAt,
          joinedFrom,
          joinedThrough,
          freeCalendarMonths,
          evidenceReference,
          publicTitle,
          publicDescription,
          internalDescription,
          capacity);
    }
  }
}
