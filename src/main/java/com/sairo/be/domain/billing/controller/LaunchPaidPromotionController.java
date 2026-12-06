package com.sairo.be.domain.billing.controller;

import com.sairo.be.domain.billing.service.FlatRateQuoteService.PlanCode;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.ConsentRequest;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.ContractRequest;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.PromotionStatus;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.WithdrawRequest;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.IdempotentRequests;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RequiresAccess(AccessPermission.OWNER)
@RestController
@RequestMapping("/api/subscriptions/launch-paid-promotion")
public class LaunchPaidPromotionController {

  private final LaunchPaidPromotionService promotions;

  public LaunchPaidPromotionController(LaunchPaidPromotionService promotions) {
    this.promotions = promotions;
  }

  @Operation(
      summary = "출시 유료 프로모션 상태와 신청 조건 조회",
      description =
          "자격, 요금제별 첫 결제 금액과 무료 개월, 전체 일정을 서버가 계산해 돌려준다. planCode를 주면 그 요금제의 계약 문구와 해시를 함께 준다.")
  @GetMapping
  public ResponseEntity<PromotionStatus> current(
      @AuthenticationPrincipal StaffPrincipal owner,
      @RequestParam(name = "planCode", required = false) PlanCode planCode) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(promotions.status(owner, planCode));
  }

  @Operation(
      summary = "출시 유료 프로모션 계약 확정",
      description = "신청 기간 안에서 요금제와 혜택 조건을 확정한다. 결제는 실행하지 않는다. 같은 멱등키 재요청은 같은 결과를 돌려준다.")
  @PostMapping("/contract")
  public ResponseEntity<PromotionStatus> contract(
      @AuthenticationPrincipal StaffPrincipal owner,
      @RequestHeader(name = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody ContractRequest request) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(promotions.contract(owner, request, idempotencyKey));
  }

  @Operation(
      summary = "출시 유료 프로모션 자동 갱신 결제 동의",
      description = "등록한 카드와 서버 문구 해시를 다시 확인해 동의만 기록한다. 첫 할인 결제는 첫 결제 요청 API에서 대표가 직접 승인한다.")
  @PostMapping("/consent")
  public ResponseEntity<PromotionStatus> consent(
      @AuthenticationPrincipal StaffPrincipal owner,
      @RequestHeader(name = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody ConsentRequest request) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(promotions.consent(owner, request, idempotencyKey));
  }

  @Operation(
      summary = "출시 유료 프로모션 계약 철회(첫 결제 전)",
      description =
          "첫 할인 결제가 승인되기 전에만 철회할 수 있다. 철회하면 미결제 청구서는 취소되고 기존 구매 동의는 다시 쓰이지 않으며, 사무소는 기존 결제 경로로"
              + " 돌아간다. 같은 사무소는 다시 신청할 수 없다. 같은 멱등키 재요청과 이미 철회한 계약의 재요청은 같은 결과를 돌려준다.")
  @PostMapping("/withdraw")
  public ResponseEntity<PromotionStatus> withdraw(
      @AuthenticationPrincipal StaffPrincipal owner,
      @RequestHeader(name = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody WithdrawRequest request) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(promotions.withdraw(owner, request, idempotencyKey));
  }
}
