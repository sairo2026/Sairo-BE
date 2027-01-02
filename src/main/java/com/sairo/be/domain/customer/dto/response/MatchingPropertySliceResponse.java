package com.sairo.be.domain.customer.dto.response;

import com.sairo.be.domain.property.dto.response.PropertyListItemResponse;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

public record MatchingPropertySliceResponse(
    List<Item> items, int size, boolean hasNext, @Schema(nullable = true) String nextCursor) {

  @Schema(name = "MatchingPropertyItem")
  public record Item(
      Long propertyId,
      String name,
      @Schema(nullable = true) String address,
      @Schema(nullable = true) String addressDetail,
      String categoryName,
      String dealType,
      @Schema(nullable = true) Long salePrice,
      @Schema(nullable = true) Long depositAmount,
      @Schema(nullable = true) Long monthlyRentAmount,
      @Schema(nullable = true) BigDecimal exclusiveAreaSqm,
      @Schema(nullable = true) BigDecimal supplyAreaSqm,
      @Schema(nullable = true) LocalDate moveInDate,
      boolean moveInNegotiable,
      @Schema(nullable = true) PropertyListItemResponse.CoverPhoto coverPhoto,
      List<DemandMatchReason> reasons,
      boolean excluded,
      @Schema(nullable = true) DemandMatchExclusionResponses.Exclusion exclusion) {}
}
