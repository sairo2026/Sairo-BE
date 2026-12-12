package com.sairo.be.domain.visit.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.OffsetDateTime;

public record GuestPrivacyIntakeResponse(
    OffsetDateTime receivedAt,
    OffsetDateTime resultDueAt,
    String contactChannel,
    String maskedContact,
    @JsonInclude(JsonInclude.Include.NON_NULL) String receiptCode,
    @JsonInclude(JsonInclude.Include.NON_NULL) OffsetDateTime receiptExpiresAt) {}
