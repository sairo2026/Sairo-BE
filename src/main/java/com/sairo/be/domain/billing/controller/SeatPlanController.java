package com.sairo.be.domain.billing.controller;

import com.sairo.be.domain.billing.service.SeatPlanQuery;
import com.sairo.be.domain.billing.service.SeatPlanQuery.Capacity;
import com.sairo.be.domain.billing.service.SeatPlanQuery.Offer;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RequiresAccess(AccessPermission.OWNER)
@RestController
public class SeatPlanController {

  private final SeatPlanQuery query;

  public SeatPlanController(SeatPlanQuery query) {
    this.query = query;
  }

  @Operation(summary = "준비 중인 사용자 정원 기반 요금제 조회")
  @GetMapping("/api/billing/seat-plan-preview")
  public List<Offer> offers() {
    return query.offers();
  }

  @Operation(
      summary = "현재 사무소의 사용자 정원과 사용 현황 조회",
      description =
          "좌석 약정이 우선이며, 없으면 철회하지 않은 유료 계약 가운데 가장 작은 정원을 확정 시점부터 표시한다."
              + " 환불로 닫힌 계약의 정원도 계속 적용된다. ACTIVE는 좌석 기준이며 결제 승인 여부는 구독 상태에서 확인한다."
              + " 약정이 만료된 EXPIRED는 남은 좌석이 0이고, 구독이 끝난 계약의 EXPIRED는 정원까지 남은 좌석을 표시한다."
              + " 월 요금은 할인 전 계약 금액이다.")
  @GetMapping("/api/subscriptions/seat-capacity")
  public Capacity capacity(@AuthenticationPrincipal StaffPrincipal owner) {
    return query.capacity(owner.officeId());
  }
}
