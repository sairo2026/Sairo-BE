package com.sairo.be.domain.customer.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public record PropertyBuildingSliceResponse(
    List<BuildingGroup> items,
    int size,
    boolean hasNext,
    @Schema(nullable = true) String nextCursor) {

  @Schema(name = "PropertyBuildingGroup")
  public record BuildingGroup(
      String address,
      int propertyCount,
      @Schema(description = "매물이 1,000건을 넘어 다 세지 않았으면 참이다.") boolean countCapped) {}
}
