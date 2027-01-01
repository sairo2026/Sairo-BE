package com.sairo.be.domain.customer.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public record CustomerConsultationRevisionListResponse(List<Item> items) {

  public record Item(
      OffsetDateTime previousOccurredAt,
      String previousContent,
      String previousConsultationType,
      String correctedBy,
      OffsetDateTime correctedAt,
      String correctionReason,
      @Schema(
              nullable = true,
              allowableValues = {"PHONE", "SMS", "MESSENGER", "IN_PERSON"})
          String previousContactMethod) {}
}
