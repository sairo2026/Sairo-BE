package com.sairo.be.domain.customer.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

public record CustomerFilterResponse(
    List<Item> items,
    @Schema(nullable = true) String nextCursor,
    boolean hasNext,
    @Schema(description = "정해진 범위까지만 훑어 size를 못 채웠다. nextCursor로 이어 찾는다.") boolean partial,
    @Schema(
            nullable = true,
            allowableValues = {"NO_CUSTOMERS", "NO_MATCH"})
        String emptyReason) {

  public record Item(
      Long customerId,
      String name,
      boolean corporation,
      @Schema(nullable = true) String phone,
      List<String> roles,
      Long managingMembershipId,
      String managingMemberName,
      @Schema(nullable = true) OffsetDateTime deletedAt,
      OffsetDateTime createdAt,
      OffsetDateTime updatedAt,
      Long version,
      @Schema(nullable = true, description = "가장 늦은 상담 시각") OffsetDateTime lastContactAt,
      @Schema(nullable = true, description = "끝나지 않은 재연락 업무 가운데 가장 이른 예정일. 지난 날짜일 수 있다")
          LocalDate nextContactOn) {}
}
