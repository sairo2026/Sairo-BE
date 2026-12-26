package com.sairo.be.domain.billing.dto.response;

import com.sairo.be.domain.billing.service.AmountBreakdown;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "구독 현황 응답")
public record SubscriptionCurrentResponse(
    String status,
    String plan,
    int memberCount,
    String priceVersion,
    StartCustomer startCustomer,
    int pendingPriceChangeNoticeCount,
    OffsetDateTime trialEndsAt,
    OffsetDateTime currentPeriodEnd,
    OffsetDateTime nextChargeAt,
    Long nextChargeAmount,
    OffsetDateTime firstBillingScheduledAt,
    OffsetDateTime prePaymentSince,
    OffsetDateTime pastDueSince,
    OffsetDateTime restrictedAt,
    OffsetDateTime terminationAt,
    OffsetDateTime cancellationEffectiveAt,
    long outstandingAmount,
    boolean canRetryPayment,
    LatestInvoice latestInvoice,
    PaymentMethod paymentMethod,
    Readiness readiness,
    boolean isInReturnPeriod,
    OffsetDateTime returnPeriodEndsAt,
    Long officeId,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt,
    Long version,
    Long subscriptionId,
    @Schema(
            description =
                "다음 결제 금액(nextChargeAmount)의 공급가액·부가세·합계 분해. 계약·청구서에 저장된 부가세를 쓰고, nextChargeAmount가 null이면 null. totalAmount는 nextChargeAmount와 같다",
            nullable = true)
        AmountBreakdown nextChargeBreakdown) {

  public record StartCustomer(Long agreementId, String priceVersion, OffsetDateTime priceEndsAt) {}

  public record LatestInvoice(
      Long invoiceId, String status, OffsetDateTime nextRetryAt, String lastFailureCategory) {}

  public record PaymentMethod(String cardIssuer, String cardLast4, OffsetDateTime registeredAt) {}

  public record Readiness(
      boolean hasValidConsent, boolean hasBillingKey, boolean legacyPurchaseConsentAvailable) {}
}
