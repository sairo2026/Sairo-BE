package com.sairo.be.domain.billing.controller;

import com.sairo.be.domain.billing.service.LaunchOfferService;
import com.sairo.be.domain.billing.service.LaunchOfferService.OfferResponse;
import com.sairo.be.domain.billing.service.LaunchPromotionPolicyService.PolicySummary;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
public class LaunchOfferController {
  private final LaunchOfferService offers;

  public LaunchOfferController(LaunchOfferService offers) {
    this.offers = offers;
  }

  @Operation(summary = "공개가 승인된 정액제 및 일반 출시 혜택 조회")
  @RequiresAccess(AccessPermission.PUBLIC)
  @GetMapping("/api/public/launch-offer")
  public ResponseEntity<OfferResponse> launchOffer() {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(offers.current());
  }

  @Operation(summary = "공개 일반 출시 프로모션 정책 조회")
  @RequiresAccess(AccessPermission.PUBLIC)
  @GetMapping("/api/public/launch-promotion-policy")
  public ResponseEntity<PolicySummary> promotionPolicy() {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(offers.publicPolicySummary());
  }
}
