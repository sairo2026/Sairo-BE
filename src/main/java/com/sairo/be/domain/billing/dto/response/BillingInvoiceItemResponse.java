package com.sairo.be.domain.billing.dto.response;

import com.sairo.be.domain.billing.service.AmountBreakdown;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "청구서 목록 항목")
public record BillingInvoiceItemResponse(
    Long invoiceId,
    @Schema(description = "발행 당시 청구 기간 시작") OffsetDateTime periodStart,
    @Schema(description = "발행 당시 청구 기간 종료") OffsetDateTime periodEnd,
    @Schema(description = "승인 기준 첫 유료 이용 시작. 별도 확정 기간이 없으면 null", nullable = true)
        OffsetDateTime firstPaidServiceStart,
    @Schema(description = "승인 기준 유료 이용 종료(무료 기간 제외). 별도 확정 기간이 없으면 null", nullable = true)
        OffsetDateTime firstPaidServiceEnd,
    long amount,
    int memberCount,
    long consentAmountLimit,
    String status,
    long refundedAmount,
    long refundableAmount,
    @Schema(description = "청구서에 저장된 공급가액·부가세와 합계(amount). 저장된 분해가 없는 과거 청구서는 null", nullable = true)
        AmountBreakdown amountBreakdown) {}
