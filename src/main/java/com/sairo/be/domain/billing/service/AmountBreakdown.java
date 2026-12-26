package com.sairo.be.domain.billing.service;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "부가세 포함 합계의 분해. 공급가액과 부가세를 더하면 합계와 같다. 표시용이며 결제 금액을 바꾸지 않는다.")
public record AmountBreakdown(
    @Schema(description = "공급가액(원). 합계에서 부가세를 뺀 값") long supplyAmount,
    @Schema(description = "부가세(원). 청구서에 저장되는 값과 같은 규칙으로 계산한 값") long vatAmount,
    @Schema(description = "부가세 포함 합계(원). 실제 결제 금액") long totalAmount) {

  public static AmountBreakdown ofStoredVat(long totalAmount, long vatAmount) {
    return new AmountBreakdown(totalAmount - vatAmount, vatAmount, totalAmount);
  }

  public static AmountBreakdown ofNullableStoredVat(Long totalAmount, Long vatAmount) {
    if (totalAmount == null || vatAmount == null) {
      return null;
    }
    return ofStoredVat(totalAmount.longValue(), vatAmount.longValue());
  }

  public static AmountBreakdown flatRate(long totalAmount, int vatRateBp) {
    return ofStoredVat(
        totalAmount, LaunchPaidPromotionSchedule.vatIncluded(totalAmount, vatRateBp));
  }

  public static AmountBreakdown legacy(long totalAmount, int vatRateBp) {
    return ofStoredVat(totalAmount, VatCalculator.vatAmount(totalAmount, vatRateBp));
  }
}
