package com.sairo.be.domain.support.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

public record EnterpriseLeadStatusResponse(
    Long leadId,
    String status,
    @Schema(nullable = true) Long quoteId,
    @Schema(nullable = true) Integer quoteVersion,
    @Schema(nullable = true) Long quoteAmount,
    @Schema(nullable = true) OffsetDateTime quoteExpiresAt,
    boolean quoteAcceptanceOpen,
    @Schema(nullable = true) String quoteTermsHash,
    @Schema(nullable = true) QuoteTerms quoteTerms,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt,
    Long version) {

  public record QuoteTerms(
      String copyVersion,
      int officeCount,
      int seatCount,
      long taxAmount,
      LocalDate deliveryDueAt,
      String paymentMethod,
      String serviceScope,
      String refundTerms,
      List<CheckItem> checkItems) {}

  public record CheckItem(String code, String text) {}
}
