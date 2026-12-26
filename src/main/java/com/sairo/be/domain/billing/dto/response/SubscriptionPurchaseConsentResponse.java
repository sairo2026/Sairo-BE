package com.sairo.be.domain.billing.dto.response;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.sairo.be.domain.billing.service.AmountBreakdown;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "구독 구매 동의 저장 결과")
public record SubscriptionPurchaseConsentResponse(
    String termsVersion,
    long totalAmountInclVat,
    long vatAmount,
    long amountLimit,
    @JsonFormat(without = JsonFormat.Feature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
        OffsetDateTime agreedAt) {

  @Schema(description = "합계·부가세·공급가액 분해. totalAmount는 totalAmountInclVat, vatAmount는 vatAmount와 같다")
  @JsonProperty(value = "amountBreakdown", access = JsonProperty.Access.READ_ONLY)
  public AmountBreakdown amountBreakdown() {
    return AmountBreakdown.ofStoredVat(totalAmountInclVat, vatAmount);
  }
}
