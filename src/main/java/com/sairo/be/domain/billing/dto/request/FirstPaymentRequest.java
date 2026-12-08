package com.sairo.be.domain.billing.dto.request;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.util.UUID;

public record FirstPaymentRequest(
    @NotNull UUID contractId,
    @Positive int expectedPriceRevision,
    @Positive long expectedAmountWon) {}
