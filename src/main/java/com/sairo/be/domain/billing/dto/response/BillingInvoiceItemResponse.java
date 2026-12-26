package com.sairo.be.domain.billing.dto.response;

import com.sairo.be.domain.billing.service.AmountBreakdown;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "청구서 목록 항목")
public record BillingInvoiceItemResponse(
    Long invoiceId,
    OffsetDateTime periodStart,
    OffsetDateTime periodEnd,
    long amount,
    int memberCount,
    long consentAmountLimit,
    String status,
    long refundedAmount,
    long refundableAmount,
    @Schema(description = "청구서에 저장된 공급가액·부가세와 합계(amount). 저장된 분해가 없는 과거 청구서는 null", nullable = true)
        AmountBreakdown amountBreakdown) {}
