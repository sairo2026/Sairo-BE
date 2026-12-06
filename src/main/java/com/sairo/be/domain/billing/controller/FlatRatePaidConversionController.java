package com.sairo.be.domain.billing.controller;

import com.sairo.be.domain.billing.service.FlatRatePaidConversionService;
import com.sairo.be.domain.billing.service.FlatRatePaidConversionService.ConsentRequest;
import com.sairo.be.domain.billing.service.FlatRatePaidConversionService.Conversion;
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
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RequiresAccess(AccessPermission.OWNER)
@RestController
@RequestMapping("/api/subscriptions/flat-rate-paid-conversion")
public class FlatRatePaidConversionController {

  private final FlatRatePaidConversionService conversions;

  public FlatRatePaidConversionController(FlatRatePaidConversionService conversions) {
    this.conversions = conversions;
  }

  @Operation(
      summary = "무료 이용 종료 뒤 유료 이어가기 상태와 동의 문구 조회",
      description =
          "자동 전환은 없다. 무료 기간이 끝나고 유효한 카드가 있을 때만 동의할 수 있고, 첫 결제는 동의 뒤 대표가 첫 결제 요청 API로 직접 승인한다.")
  @GetMapping
  public ResponseEntity<Conversion> current(@AuthenticationPrincipal StaffPrincipal owner) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(conversions.status(owner));
  }

  @Operation(
      summary = "무료 이용 종료 뒤 유료 이어가기 동의 기록",
      description = "동의는 청구가 아니다. 서버가 만든 문구 해시와 금액을 다시 확인하고, 결제는 동의 뒤 첫 결제 요청 API에서만 시작한다.")
  @PostMapping
  public ResponseEntity<Conversion> consent(
      @AuthenticationPrincipal StaffPrincipal owner,
      @RequestHeader(name = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody ConsentRequest request) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(conversions.consent(owner, request, idempotencyKey));
  }
}
