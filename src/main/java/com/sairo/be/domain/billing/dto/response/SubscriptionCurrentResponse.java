package com.sairo.be.domain.billing.dto.response;

import com.sairo.be.domain.billing.service.AmountBreakdown;
import com.sairo.be.domain.billing.service.InvoiceIssuer;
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
                "다음 결제 금액(nextChargeAmount)의 공급가액·부가세·합계 분해. 계약·청구서에 저장된 부가세를 쓰고, nextChargeAmount가"
                    + " null이면 null. totalAmount는 nextChargeAmount와 같다",
            nullable = true)
        AmountBreakdown nextChargeBreakdown,
    @Schema(description = "plan 값의 근거. MEMBER_COUNT는 현재 이용 인원으로 계산한 값이고, STORED는 구독에 저장된 값이다")
        PlanBasis planBasis,
    @Schema(description = "정액제 계약으로 확정한 요금제 코드. 정액제 계약이 없으면 null", nullable = true)
        String contractPlan,
    @Schema(
            description =
                "지금 재결제하면 이용하게 될 기간, 그다음 결제 예정 시각, 결제할 청구서와 금액(원). invoiceId가 null이면 청구서를 새로 만들어"
                    + " 결제한다. canRetryPayment가 false면 null",
            nullable = true)
        RetryPeriod retryPeriod) {

  public record RetryPeriod(
      OffsetDateTime startsAt,
      OffsetDateTime endsAt,
      OffsetDateTime nextChargeAt,
      @Schema(nullable = true) Long invoiceId,
      @Schema(
              description = "결제할 금액(원). invoiceId가 null인데 이 값도 null이면 지금은 화면에서 결제할 수 없어 고객센터로 안내한다",
              nullable = true)
          Long amount) {}

  public enum PlanBasis {
    MEMBER_COUNT,
    STORED
  }

  public record StartCustomer(Long agreementId, String priceVersion, OffsetDateTime priceEndsAt) {}

  public record LatestInvoice(
      Long invoiceId, String status, OffsetDateTime nextRetryAt, String lastFailureCategory) {}

  public record PaymentMethod(
      String cardIssuer,
      @Schema(description = "카드 끝 네 자리. 결제대행사가 일부를 가려 실제 번호를 모르면 null", nullable = true)
          String cardLast4,
      OffsetDateTime registeredAt) {}

  public record Readiness(
      boolean hasValidConsent,
      boolean hasBillingKey,
      boolean legacyPurchaseConsentAvailable,
      @Schema(description = "조회 시점의 카드 등록창 이용 가능 여부. 등록과 결제 시 재인증 및 권한을 별도 확인한다.")
          boolean cardRegistrationAvailable,
      @Schema(
              description = "카드 등록 제한 사유. FEATURE_NOT_OPEN 또는 PAYMENT_SYSTEM_UNAVAILABLE",
              nullable = true)
          String cardRegistrationBlockedReason,
      @Schema(
              description =
                  "인증 취소 뒤 재승인된 사무소가 결제 전에 다시 해야 할 일. CARD_AND_CONSENT면 카드를 먼저 등록하고 동의한다."
                      + " 해당하지 않거나 모두 마쳤으면 null",
              nullable = true)
          ReapprovalRestart reapprovalRestart,
      @Schema(
              description =
                  "미납이거나 반환 기간인 구독을 지금 다시 결제할 수 없는 까닭. NEW_CONSENT_REQUIRED면 새로 동의한 뒤 결제할 수 있다."
                      + " BILLING_DAY_CHANGED는 오늘이 동의한 결제일이 아니고 지금은 새로 동의받을 수 없는 경우,"
                      + " CONSENT_NOT_RENEWABLE은 유효한 동의가 없고 지금은 새로 동의받을 수 없는 경우라 고객센터로 안내한다."
                      + " SEAT_LIMIT_EXCEEDED는 이용 인원이 계약 정원을 넘은 경우다. 카드가 없거나 결제를 확인하는 중인 것은 여기에 넣지"
                      + " 않는다",
              nullable = true)
          InvoiceIssuer.RetryBlockedReason retryBlockedReason) {}

  public enum ReapprovalRestart {
    CARD_AND_CONSENT,
    CARD,
    CONSENT
  }
}
