package com.sairo.be.domain.ops.controller;

import com.sairo.be.domain.ops.service.OpsLaunchPromotionTargetService;
import com.sairo.be.domain.ops.service.OpsLaunchPromotionTargetService.SpecialOffer;
import com.sairo.be.domain.ops.service.OpsLaunchPromotionTargetService.TargetIdentity;
import com.sairo.be.domain.ops.service.OpsLaunchPromotionTargetService.TargetView;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresOperatorRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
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
@RequestMapping("/api/ops/launch-promotion-targets")
@RequiresAccess(AccessPermission.OPERATOR)
@Tag(name = "OPS")
public class OpsLaunchPromotionTargetController {

  private final OpsLaunchPromotionTargetService service;

  public OpsLaunchPromotionTargetController(OpsLaunchPromotionTargetService service) {
    this.service = service;
  }

  @Operation(summary = "출시 프로모션 특별 대상 제안", description = "승인 전에는 효력이 없어 재인증 없이 제안한다.")
  @PostMapping
  @RequiresOperatorRole(OperatorRole.OPS)
  @ResponseStatus(HttpStatus.CREATED)
  public TargetView propose(
      @Valid @RequestBody ConfirmTargetRequest body,
      @AuthenticationPrincipal OperatorPrincipal principal) {
    return service.propose(principal.operatorId(), body.toIdentity());
  }

  @Operation(summary = "출시 프로모션 특별 대상 제안 상태 조회")
  @GetMapping("/{targetId}")
  @RequiresOperatorRole({OperatorRole.OPS, OperatorRole.BILLING})
  public TargetView read(
      @PathVariable long targetId, @AuthenticationPrincipal OperatorPrincipal principal) {
    return service.read(principal.operatorId(), targetId);
  }

  @Operation(
      summary = "출시 프로모션 특별 대상 별도 승인",
      description = "5분 재인증이 필요하다. 제안·재확인한 운영자와 다른 운영자가 승인하며, 활성 대표는 대표 단독 결정으로 승인할 수 있다.")
  @PostMapping("/{targetId}/approve")
  @RequiresOperatorRole(OperatorRole.BILLING)
  public TargetView approve(
      @PathVariable long targetId,
      @Valid @RequestBody ConfirmTargetRequest body,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return service.approve(principal.operatorId(), targetId, body.toIdentity(), session);
  }

  @Operation(summary = "비활성 운영자가 제안한 특별 혜택 대상 재확인", description = "승인 전에는 효력이 없어 재인증 없이 재확인한다.")
  @PostMapping("/{targetId}/reconfirm")
  @RequiresOperatorRole(OperatorRole.OPS)
  public TargetView reconfirm(
      @PathVariable long targetId,
      @Valid @RequestBody ConfirmTargetRequest body,
      @AuthenticationPrincipal OperatorPrincipal principal) {
    return service.reconfirm(principal.operatorId(), targetId, body.toIdentity());
  }

  public record ConfirmTargetRequest(
      @NotBlank @Size(max = 100) String registrationAuthority,
      @NotBlank @Size(max = 30) String realEstateLicenseNumber,
      @NotNull SpecialOffer offer,
      @Schema(description = "내부 근거 참조 코드") @NotBlank @Size(max = 200) String evidenceReference) {
    TargetIdentity toIdentity() {
      return new TargetIdentity(
          registrationAuthority, realEstateLicenseNumber, offer, evidenceReference);
    }
  }
}
