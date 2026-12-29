package com.sairo.be.domain.property.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

@Schema(description = "매물 목록 항목")
public record PropertyListItemResponse(
    Long propertyId,
    String name,
    @Schema(nullable = true) String address,
    @Schema(nullable = true) String addressDetail,
    @Schema(nullable = true) String buildingName,
    Long categoryId,
    String categoryName,
    String registrationStage,
    @Schema(nullable = true) Long managingMembershipId,
    @Schema(nullable = true) String managingMemberName,
    String occupancyStatus,
    List<String> ownerNames,
    List<String> occupantNames,
    @Schema(nullable = true) LocalDate leaseEndDate,
    @Schema(nullable = true) String leaseEndSource,
    @Schema(nullable = true) String memo,
    List<ActiveOfferSummary> activeOfferSummary,
    OffsetDateTime updatedAt,
    Long officeId,
    OffsetDateTime createdAt,
    Long version,
    @Schema(nullable = true) BigDecimal exclusiveAreaSqm,
    @Schema(nullable = true) BigDecimal commonAreaSqm,
    @Schema(nullable = true) BigDecimal supplyAreaSqm,
    @Schema(nullable = true) BigDecimal landAreaSqm,
    @Schema(nullable = true) BigDecimal grossFloorAreaSqm,
    @Schema(nullable = true) CoverPhoto coverPhoto) {

  public record CoverPhoto(
      Long photoId,
      @Schema(description = "같은 출처의 작은 그림 경로이다. 만들 수 없는 사진이면 그 경로가 404이다.") String thumbnailUrl) {}

  public record ActiveOfferSummary(
      String dealType,
      String status,
      @Schema(nullable = true) Long salePrice,
      @Schema(nullable = true) Long depositAmount,
      @Schema(nullable = true) Long monthlyRentAmount,
      @Schema(nullable = true) Long premiumAmount) {}
}
