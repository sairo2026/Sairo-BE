package com.sairo.be.domain.billing.dto.request;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Positive;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import tools.jackson.databind.JsonNode;

public record ConfirmedRetryRequest(
    @Schema(
            description = "결제할 미납 청구서 번호. retryPeriod.invoiceId가 null이면 비우고 startsOn을 보낸다",
            nullable = true)
        @Positive
        Long invoiceId,
    @Positive long amount,
    @Schema(description = "retryPeriod.startsAt의 한국 날짜. invoiceId를 비울 때만 쓰며 꼭 보낸다", nullable = true)
        LocalDate startsOn) {
  @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
  public static ConfirmedRetryRequest parse(JsonNode body) {
    LocalDate startsOn = date(body.path("startsOn"));
    JsonNode invoiceId = body.path("invoiceId");
    boolean issues = startsOn != null && (invoiceId.isMissingNode() || invoiceId.isNull());
    return new ConfirmedRetryRequest(
        issues ? null : integer(invoiceId), integer(body.path("amount")), startsOn);
  }

  private static LocalDate date(JsonNode value) {
    if (value.isMissingNode() || value.isNull()) {
      return null;
    }
    if (!value.isString()) {
      throw new IllegalArgumentException("Expected a date");
    }
    try {
      return LocalDate.parse(value.stringValue());
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException("Expected a date", e);
    }
  }

  private static long integer(JsonNode value) {
    // Reject coercion of a fractional invoice ID or charge amount to a different integer.
    if (!value.isIntegralNumber() || !value.canConvertToLong()) {
      throw new IllegalArgumentException("Expected a whole number");
    }
    return value.longValue();
  }
}
