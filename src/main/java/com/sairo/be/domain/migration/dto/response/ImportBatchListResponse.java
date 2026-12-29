package com.sairo.be.domain.migration.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

@Schema(
    description =
        "이전 실행 이력. 월 실행 횟수 제한은 없다. page 또는 size를 보낸 요청에만 page, size, totalElements, hasNext가 함께"
            + " 온다.")
public record ImportBatchListResponse(
    List<Item> items,
    @Schema(description = "옛 화면을 위한 고정값. monthlyLimitUnlimited가 true이면 쓰지 않는다.")
        int remainingThisMonth,
    @Schema(description = "월 실행 횟수 제한이 없으면 true") boolean monthlyLimitUnlimited,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Integer page,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Integer size,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Long totalElements,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Boolean hasNext,
    @Schema(description = "이 직원이 올릴 수 있는 자료 유형") List<String> targetTypes,
    @Schema(description = "가져오기 묶음(/api/import-sessions)을 쓸 수 있으면 true") boolean sessions,
    @Schema(nullable = true, description = "큰 파일 올리기(/api/import-uploads). 쓸 수 없으면 null")
        LargeUpload largeUpload) {

  public ImportBatchListResponse(
      List<Item> items,
      int remainingThisMonth,
      boolean monthlyLimitUnlimited,
      List<String> targetTypes,
      LargeUpload largeUpload) {
    this(
        items,
        remainingThisMonth,
        monthlyLimitUnlimited,
        null,
        null,
        null,
        null,
        targetTypes,
        largeUpload);
  }

  public ImportBatchListResponse(
      List<Item> items,
      int remainingThisMonth,
      boolean monthlyLimitUnlimited,
      Integer page,
      Integer size,
      Long totalElements,
      Boolean hasNext,
      List<String> targetTypes,
      LargeUpload largeUpload) {
    this(
        items,
        remainingThisMonth,
        monthlyLimitUnlimited,
        page,
        size,
        totalElements,
        hasNext,
        targetTypes,
        true,
        largeUpload);
  }

  public record LargeUpload(int partBytes, long maxBytes, int maxRows, List<String> extensions) {}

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
      Long version,
      @Schema(nullable = true) Integer unprocessedCount,
      @Schema(description = "실패했거나 처리하지 못한 줄을 다시 처리할 수 있으면 true") boolean retryable,
      @Schema(nullable = true, description = "가져오기 묶음 번호") Long sessionId) {}
}
