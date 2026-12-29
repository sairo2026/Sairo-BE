package com.sairo.be.domain.customer.dto.response;

import com.sairo.be.domain.property.dto.response.PropertyListItemResponse;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

public record FieldSearchResponse(
    List<PropertyHit> properties,
    boolean moreProperties,
    List<CustomerHit> customers,
    boolean moreCustomers,
    @Schema(description = "일부 조회가 제한 시간 안에 끝나지 않아 빠진 결과가 있을 수 있으면 참이다.") boolean incomplete,
    @Schema(description = "찾은 매물의 계약과 내가 담당하는 계약. 최대 10건") List<ContractHit> contracts,
    @Schema(description = "계약이 더 있으면 참이다.") boolean moreContracts) {

  @Schema(name = "FieldSearchContract")
  public record ContractHit(
      Long contractId,
      Long propertyId,
      String propertyName,
      @Schema(nullable = true) String addressDetail,
      String dealType,
      String contractStatus,
      @Schema(nullable = true) LocalDate signedDate,
      @Schema(nullable = true) LocalDate leaseStartDate,
      @Schema(nullable = true) LocalDate leaseEndDate,
      boolean assignedToMe,
      @Schema(description = "내가 담당하는 계약에서만 주고 아니면 null이다.", nullable = true)
          String sellerLandlordName,
      @Schema(description = "내가 담당하는 계약에서만 주고 아니면 null이다.", nullable = true)
          String buyerTenantName) {}

  public record PropertyHit(
      Long propertyId,
      String name,
      @Schema(nullable = true) String address,
      @Schema(nullable = true) String addressDetail,
      @Schema(nullable = true) String buildingName,
      String registrationStage,
      @Schema(nullable = true) BigDecimal exclusiveAreaSqm,
      @Schema(nullable = true) PropertyListItemResponse.CoverPhoto coverPhoto,
      List<LinkedPersonResponse> people,
      @Schema(description = "연결된 사람이 더 있으면 참이다.") boolean morePeople) {}

  public record CustomerHit(
      Long customerId,
      String name,
      @Schema(nullable = true) String phone,
      List<LinkedProperty> properties,
      @Schema(description = "연결된 매물이 더 있으면 참이다.") boolean moreProperties) {}

  public record LinkedProperty(
      Long propertyId, String name, @Schema(nullable = true) String addressDetail, String role) {}
}
