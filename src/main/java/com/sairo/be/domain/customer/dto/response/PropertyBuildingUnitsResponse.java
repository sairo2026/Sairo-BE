package com.sairo.be.domain.customer.dto.response;

import com.sairo.be.domain.property.dto.response.PropertyListItemResponse;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.util.List;

public record PropertyBuildingUnitsResponse(
    String address,
    int propertyCount,
    boolean countCapped,
    List<DongCount> dongs,
    List<UnitItem> units,
    @Schema(description = "200건을 넘어 일부만 담았으면 참이다. 동을 골라 다시 조회한다.") boolean unitsTruncated) {

  @Schema(name = "PropertyBuildingDong")
  public record DongCount(
      @Schema(description = "상세주소에서 동을 읽을 수 없으면 null이다.", nullable = true) String dong,
      int propertyCount) {}

  @Schema(name = "PropertyBuildingUnit")
  public record UnitItem(
      Long propertyId,
      String name,
      @Schema(nullable = true) String addressDetail,
      @Schema(nullable = true) String dong,
      @Schema(nullable = true) String ho,
      @Schema(nullable = true) Integer floor,
      String registrationStage,
      String occupancyStatus,
      @Schema(nullable = true) BigDecimal exclusiveAreaSqm,
      List<PropertyListItemResponse.ActiveOfferSummary> offers,
      @Schema(nullable = true) PropertyListItemResponse.CoverPhoto coverPhoto,
      List<LinkedPersonResponse> people,
      @Schema(description = "연결된 사람이 더 있으면 참이다.") boolean morePeople) {}
}
