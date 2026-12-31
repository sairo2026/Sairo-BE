package com.sairo.be.domain.billing.dto.response;

import com.sairo.be.domain.billing.service.AmountBreakdown;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

@Schema(description = "청구서 상세 응답. 결제 시도 이력과 증빙 발급 상태를 포함한다. 결제 키는 담지 않는다.")
public record BillingInvoiceDetailResponse(
    Long invoiceId,
    @Schema(description = "발행 당시 청구 기간 시작") OffsetDateTime periodStart,
    @Schema(description = "발행 당시 청구 기간 종료") OffsetDateTime periodEnd,
    @Schema(description = "승인 기준 첫 유료 이용 시작. 별도 확정 기간이 없으면 null", nullable = true)
        OffsetDateTime firstPaidServiceStart,
    @Schema(description = "승인 기준 유료 이용 종료(무료 기간 제외). 별도 확정 기간이 없으면 null", nullable = true)
        OffsetDateTime firstPaidServiceEnd,
    long amount,
    Long supplyAmount,
    Long vatAmount,
    Integer vatRateBp,
    int memberCount,
    long consentAmountLimit,
    String status,
    long refundedAmount,
    long refundableAmount,
    OffsetDateTime nextRetryAt,
    List<Attempt> attempts,
    Supplier supplier,
    List<TaxDocument> taxDocuments,
    @Schema(
            description =
                "청구서에 저장된 공급가액·부가세와 합계(amount). supplyAmount·vatAmount가 저장돼 있을 때만 채워지고, 없으면 null",
            nullable = true)
        AmountBreakdown amountBreakdown) {

  public record Attempt(
      String pgOrderId,
      String result,
      String failureCategory,
      OffsetDateTime attemptedAt,
      @Schema(description = "승인된 실제 PG 거래의 매출전표 링크. 과거 기록이나 PG가 링크를 반환하지 않은 거래는 null")
          String receiptUrl) {}

  public record Supplier(
      String businessName,
      String representativeName,
      String businessNumber,
      String address,
      Integer infoVersion) {}

  public record TaxDocument(
      Long documentId,
      String documentKind,
      String status,
      LocalDate issuedOn,
      String maskedReceiverEmail,
      Long supplyAmount,
      Long vatAmount) {}
}
