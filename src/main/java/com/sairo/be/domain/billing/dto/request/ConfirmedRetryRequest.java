package com.sairo.be.domain.billing.dto.request;

import com.fasterxml.jackson.annotation.JsonCreator;
import jakarta.validation.constraints.Positive;
import tools.jackson.databind.JsonNode;

public record ConfirmedRetryRequest(@Positive long invoiceId, @Positive long amount) {
  @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
  public static ConfirmedRetryRequest parse(JsonNode body) {
    return new ConfirmedRetryRequest(integer(body.path("invoiceId")), integer(body.path("amount")));
  }

  private static long integer(JsonNode value) {
    // Reject coercion of a fractional invoice ID or charge amount to a different integer.
    if (!value.isIntegralNumber() || !value.canConvertToLong()) {
      throw new IllegalArgumentException("Expected a whole number");
    }
    return value.longValue();
  }
}
