package com.sairo.be.domain.customer.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.sairo.be.global.security.scope.RecordScope;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

@Schema(description = "중복 후보. page 또는 size를 보낸 요청에만 page, size, totalElements, hasNext가 함께 온다.")
public record DuplicateCustomerCheckResponse(
    List<Item> items,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Integer page,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Integer size,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Long totalElements,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Boolean hasNext,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(nullable = true, description = "업무 범위를 좁힌 사무소의 직원에게만 온다. 볼 수 없는 기록과 겹치면 true")
        Boolean otherManagerOverlap,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) String overlapMessage) {

  public static DuplicateCustomerCheckResponse of(List<Item> items, Boolean otherManagerOverlap) {
    return new DuplicateCustomerCheckResponse(
        items,
        null,
        null,
        null,
        null,
        otherManagerOverlap,
        Boolean.TRUE.equals(otherManagerOverlap) ? RecordScope.OVERLAP_MESSAGE : null);
  }

  public record Item(
      Long customerId,
      String name,
      boolean isCorporation,
      @Schema(nullable = true) String phone,
      List<String> roles,
      @Schema(nullable = true) OffsetDateTime deletedAt,
      Long managingMembershipId) {}
}
