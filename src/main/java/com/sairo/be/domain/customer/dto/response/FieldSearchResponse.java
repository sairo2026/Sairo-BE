package com.sairo.be.domain.customer.dto.response;

import com.sairo.be.domain.property.dto.response.PropertyListItemResponse;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.util.List;

public record FieldSearchResponse(
    List<PropertyHit> properties,
    boolean moreProperties,
    List<CustomerHit> customers,
    boolean moreCustomers,
    @Schema(description = "일부 조회가 제한 시간 안에 끝나지 않아 빠진 결과가 있을 수 있으면 참이다.") boolean incomplete) {

  public record PropertyHit(
      Long propertyId,
      String name,
      @Schema(nullable = true) String address,
      @Schema(nullable = true) String addressDetail,
      String registrationStage,
      @Schema(nullable = true) BigDecimal exclusiveAreaSqm,
      @Schema(nullable = true) PropertyListItemResponse.CoverPhoto coverPhoto,
      List<LinkedPersonResponse> people) {}

  public record CustomerHit(
      Long customerId,
      String name,
      @Schema(nullable = true) String phone,
      List<LinkedProperty> properties) {}

  public record LinkedProperty(
      Long propertyId, String name, @Schema(nullable = true) String addressDetail, String role) {}
}
