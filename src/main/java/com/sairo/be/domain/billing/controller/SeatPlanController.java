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

  @Operation(summary = "현재 사무소의 사용자 정원과 사용 현황 조회")
  @GetMapping("/api/subscriptions/seat-capacity")
  public Capacity capacity(@AuthenticationPrincipal StaffPrincipal owner) {
    return query.capacity(owner.officeId());
  }
}
