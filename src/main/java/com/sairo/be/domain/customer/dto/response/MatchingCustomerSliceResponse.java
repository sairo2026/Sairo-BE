package com.sairo.be.domain.customer.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

public record MatchingCustomerSliceResponse(
    List<Item> items,
    int size,
    boolean hasNext,
    @Schema(nullable = true) String nextCursor,
    @Schema(nullable = true) UnavailableReason unavailableReason) {

  public enum UnavailableReason {
    ARCHIVED,
    DRAFT,
    NO_OPEN_OFFER
  }

  @Schema(name = "MatchingCustomerItem")
  public record Item(
      @Schema(
              description = "내가 담당하지 않는 고객이면 null이고 희망조건 항목도 모두 비어 있다. 대표에게는 늘 준다.",
              nullable = true)
          Long conditionId,
      Long customerId,
      String customerName,
      @Schema(nullable = true) String phone,
      @Schema(nullable = true) String dealType,
      @Schema(nullable = true) String categoryName,
      @Schema(nullable = true) Long priceMin,
      @Schema(nullable = true) Long priceMax,
      @Schema(nullable = true) Long depositMin,
      @Schema(nullable = true) Long depositMax,
      @Schema(nullable = true) Long rentMin,
      @Schema(nullable = true) Long rentMax,
      @Schema(nullable = true) BigDecimal areaMin,
      @Schema(nullable = true) BigDecimal areaMax,
      @Schema(nullable = true) LocalDate moveInDate,
      List<String> regions,
      List<DemandMatchReason> reasons,
      @Schema(nullable = true, description = "conditionId가 null이면 null이다.") Boolean excluded,
      @Schema(nullable = true) DemandMatchExclusionResponses.Exclusion exclusion) {}
}
