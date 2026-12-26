package com.sairo.be.domain.billing.dto.response;

import com.sairo.be.domain.billing.service.AmountBreakdown;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "요금제 목록과 현재 과금 인원 기준 예상 금액")
public record BillingPlanListResponse(
    String priceVersion, String priceKind, boolean vatIncluded, int memberCount, List<Plan> plans) {

  public record Plan(
      String planCode,
      Long basePrice,
      Long perSeatPrice,
      List<Tier> tiers,
      Long estimatedAmount,
      @Schema(
              description =
                  "예상 금액(estimatedAmount)의 공급가액·부가세·합계 분해. 금액이 없으면 null. totalAmount는 estimatedAmount와 같다",
              nullable = true)
          AmountBreakdown estimatedAmountBreakdown) {}

  public record Tier(
      int minMembers, Integer maxMembers, long basePrice, int includedMembers, Long perSeatPrice) {}
}
