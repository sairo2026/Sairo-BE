package com.sairo.be.domain.billing.dto.response;

import com.fasterxml.jackson.annotation.JsonFormat;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "구독 구매 동의 저장 결과")
public record SubscriptionPurchaseConsentResponse(
    String termsVersion,
    long totalAmountInclVat,
    long vatAmount,
    long amountLimit,
    @JsonFormat(without = JsonFormat.Feature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
        OffsetDateTime agreedAt) {}
