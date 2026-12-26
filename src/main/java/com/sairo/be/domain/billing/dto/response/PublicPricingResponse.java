package com.sairo.be.domain.billing.dto.response;

import com.sairo.be.domain.billing.service.AmountBreakdown;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

@Schema(description = "공개 요금 안내 응답")
public record PublicPricingResponse(
    String priceVersion,
    OffsetDateTime effectiveAt,
    String currency,
    boolean vatIncluded,
    String billingCycle,
    boolean autoRenew,
    List<PlanTier> plans,
    List<Example> examples,
    Enterprise enterprise,
    String refundPolicyVersion,
    GeneralTrial generalTrial,
    Links links,
    boolean provisionalPrice) {

  public record PlanTier(
      String planCode,
      int minMembers,
      Integer maxMembers,
      long baseAmount,
      int includedMembers,
      Long perSeatAmount,
      String imageUrl,
      @Schema(description = "기본 금액(baseAmount)의 공급가액·부가세·합계 분해. totalAmount는 baseAmount와 같다")
          AmountBreakdown baseAmountBreakdown) {}

  public record Example(
      int members,
      long monthlyAmount,
      @Schema(description = "월 금액(monthlyAmount)의 공급가액·부가세·합계 분해. totalAmount는 monthlyAmount와 같다")
          AmountBreakdown monthlyAmountBreakdown) {}

  public record Enterprise(boolean quotedByInquiry, boolean autoChargeBeforeApproval) {}

  public record GeneralTrial(
      String freeEndMode,
      Integer durationDays,
      OffsetDateTime fixedFreeEndsAt,
      OffsetDateTime applicantWindowEndsAt) {}

  public record Links(String termsUrl, String refundUrl, String privacyUrl) {}
}
