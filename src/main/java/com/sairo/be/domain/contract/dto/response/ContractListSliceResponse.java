package com.sairo.be.domain.contract.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

public record ContractListSliceResponse(
    List<Item> items,
    int size,
    boolean hasNext,
    boolean hasPrevious,
    @Schema(nullable = true, description = "다음 쪽을 이어 읽는 표지. 다음 쪽이 없으면 null") String nextCursor,
    @Schema(nullable = true, description = "이전 쪽을 거슬러 읽는 표지. 이전 쪽이 없으면 null") String prevCursor) {

  @Schema(name = "ContractListSliceItem", description = "계약 목록 항목에 잔금 예정일을 더한 것이다.")
  public record Item(
      Long contractId,
      String propertyAddress,
      String dealType,
      String contractStatus,
      @Schema(nullable = true) String leasePeriodStatus,
      String settlementStatus,
      @Schema(nullable = true) LocalDate signedDate,
      @Schema(nullable = true) LocalDate balanceDueDate,
      @Schema(nullable = true) String sellerLandlordName,
      int sellerLandlordPartyCount,
      @Schema(nullable = true) String buyerTenantName,
      int buyerTenantPartyCount,
      boolean excluded,
      @Schema(nullable = true) LocalDate leaseEndDate,
      Long managingMembershipId,
      String managingMemberName,
      List<String> missingDocumentTypes,
      Long officeId,
      OffsetDateTime createdAt,
      OffsetDateTime updatedAt,
      long version) {

    public static Item of(ContractListItem item, LocalDate balanceDueDate) {
      return new Item(
          item.contractId(),
          item.propertyAddress(),
          item.dealType(),
          item.contractStatus(),
          item.leasePeriodStatus(),
          item.settlementStatus(),
          item.signedDate(),
          balanceDueDate,
          item.sellerLandlordName(),
          item.sellerLandlordPartyCount(),
          item.buyerTenantName(),
          item.buyerTenantPartyCount(),
          item.excluded(),
          item.leaseEndDate(),
          item.managingMembershipId(),
          item.managingMemberName(),
          item.missingDocumentTypes(),
          item.officeId(),
          item.createdAt(),
          item.updatedAt(),
          item.version());
    }
  }
}
