package com.sairo.be.domain.customer.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public final class DemandMatchExclusionResponses {

  private DemandMatchExclusionResponses() {}

  @Schema(name = "DemandMatchExclusion")
  public record Exclusion(
      @Schema(
              nullable = true,
              allowableValues = {
                "CUSTOMER_DECLINED",
                "CONDITION_MISMATCH",
                "ALREADY_SHOWN",
                "DUPLICATE",
                "OTHER"
              })
          String reason,
      OffsetDateTime excludedAt,
      @Schema(nullable = true) String excludedByName) {}

  @Schema(name = "DemandMatchExclusionState")
  public record State(
      Long conditionId,
      Long propertyId,
      boolean excluded,
      @Schema(nullable = true) Exclusion exclusion) {}

  @Schema(name = "DemandMatchExclusionHistoryItem")
  public record HistoryItem(
      Long propertyId,
      String propertyName,
      @Schema(nullable = true) String reason,
      OffsetDateTime excludedAt,
      @Schema(nullable = true) String excludedByName,
      @Schema(nullable = true, description = "null이면 지금 빠져 있다.") OffsetDateTime restoredAt,
      @Schema(nullable = true) String restoredByName) {}

  @Schema(name = "DemandMatchExclusionHistory")
  public record History(
      List<HistoryItem> items,
      int size,
      boolean hasNext,
      @Schema(nullable = true) String nextCursor) {}
}
