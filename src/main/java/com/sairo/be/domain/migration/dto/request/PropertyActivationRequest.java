package com.sairo.be.domain.migration.dto.request;

import com.sairo.be.domain.property.dto.request.PropertyListRequest;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public record PropertyActivationRequest(
    Scope scope,
    @Schema(nullable = true, description = "담당자가 빈 매물에만 채울 사람. 이미 있는 담당자는 바꾸지 않는다.")
        Long managingMembershipId,
    @Schema(nullable = true, description = "가져온 자료의 담당자를 찾지 못한 매물에만 채울 사람. 생략하면 그 매물은 초안으로 남는다.")
        Long unresolvedManagerMembershipId,
    @Schema(nullable = true, description = "아직 끝나지 않은 파일을 기다릴지. 생략하면 true") Boolean afterImport) {

  @Schema(name = "PropertyActivationScope")
  public record Scope(
      @Schema(description = "IMPORT_SESSION, IMPORT_BATCH, FILTER, ITEMS") String type,
      Long sessionId,
      Long batchId,
      PropertyListRequest property,
      @Schema(description = "직접 고른 매물. 10,000건까지") List<Item> items) {}

  @Schema(name = "PropertyActivationItem")
  public record Item(
      Long propertyId, Long version, String address, String duplicateOverrideReason) {
    @Override
    public String toString() {
      return "Item[redacted]";
    }
  }
}
