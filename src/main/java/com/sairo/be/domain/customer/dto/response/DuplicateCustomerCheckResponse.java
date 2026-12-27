package com.sairo.be.domain.customer.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

@Schema(description = "중복 후보. page 또는 size를 보낸 요청에만 page, size, totalElements, hasNext가 함께 온다.")
public record DuplicateCustomerCheckResponse(
    List<Item> items,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Integer page,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Integer size,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Long totalElements,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Boolean hasNext) {

  public DuplicateCustomerCheckResponse(List<Item> items) {
    this(items, null, null, null, null);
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
