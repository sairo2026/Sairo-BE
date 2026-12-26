package com.sairo.be.domain.migration.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

@Schema(
    description =
        "이전 실행 이력과 이번 달 잔여 횟수. page 또는 size를 보낸 요청에만 page, size, totalElements, hasNext가 함께 온다.")
public record ImportBatchListResponse(
    List<Item> items,
    int remainingThisMonth,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Integer page,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Integer size,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Long totalElements,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Boolean hasNext) {

  public ImportBatchListResponse(List<Item> items, int remainingThisMonth) {
    this(items, remainingThisMonth, null, null, null, null);
  }

  public record Item(
      Long batchId,
      String fileName,
      String targetType,
      String status,
      @Schema(nullable = true) Integer rowCount,
      @Schema(nullable = true) Integer succeededCount,
      @Schema(nullable = true) Integer failedCount,
      @Schema(nullable = true) Integer skippedDuplicateCount,
      OffsetDateTime createdAt,
      @Schema(nullable = true) OffsetDateTime executedAt,
      @Schema(nullable = true) OffsetDateTime cancellableUntil,
      @Schema(nullable = true) Long supportRequestId,
      @Schema(nullable = true) String supportRequestStatus,
      boolean eligibleForSupport,
      Long officeId,
      OffsetDateTime updatedAt,
      Long version) {}
}
