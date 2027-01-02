package com.sairo.be.domain.migration.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

@Schema(
    description =
        "이전 실행 이력. 월 횟수 제한은 monthlyLimitUnlimited로 확인한다. page 또는 size를 보낸 요청에만 page, size,"
            + " totalElements, hasNext가 함께 온다.")
public record ImportBatchListResponse(
    List<Item> items,
    @Schema(
            description =
                "이번 달 남은 실행 수. monthlyLimitUnlimited가 true이면 호환용 값이므로 표시하거나 차단 기준으로 사용하지 않는다.")
        int remainingThisMonth,
    @Schema(description = "월 실행 횟수 제한이 없으면 true") boolean monthlyLimitUnlimited,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Integer page,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Integer size,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Long totalElements,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) Boolean hasNext,
    @Schema(description = "이 직원이 올릴 수 있는 자료 유형") List<String> targetTypes,
    @Schema(description = "가져오기 묶음(/api/import-sessions)을 쓸 수 있으면 true") boolean sessions,
    @Schema(description = "한 묶음에 넣고 한 번에 실행할 수 있는 파일 수") int sessionMaxFiles,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(nullable = true, description = "받은 파일의 다른 시트를 이어서 가져올 수 있으면 true. 없으면 지원하지 않는다")
        Boolean sheetFiles,
    @Schema(nullable = true, description = "큰 파일 올리기(/api/import-uploads). 쓸 수 없으면 null")
        LargeUpload largeUpload,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(nullable = true, description = "구글 시트에서 바로 가져오기. 쓸 수 없으면 필드가 없다")
        GoogleSheets googleSheets) {

  public ImportBatchListResponse(
      List<Item> items,
      int remainingThisMonth,
      boolean monthlyLimitUnlimited,
      List<String> targetTypes,
      boolean sessions,
      int sessionMaxFiles,
      Boolean sheetFiles,
      LargeUpload largeUpload,
      GoogleSheets googleSheets) {
    this(
        items,
        remainingThisMonth,
        monthlyLimitUnlimited,
        null,
        null,
        null,
        null,
        targetTypes,
        sessions,
        sessionMaxFiles,
        sheetFiles,
        largeUpload,
        googleSheets);
  }

  public record LargeUpload(
      int partBytes,
      long maxBytes,
      int maxRows,
      List<String> extensions,
      @com.fasterxml.jackson.annotation.JsonInclude(
              com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
          @Schema(nullable = true, description = "xls 조각 올리기 지원 시 적용하는 기존 파일 최대 바이트")
          Long xlsMaxBytes) {}

  public record GoogleSheets(String clientId, String pickerApiKey, String appId, String scope) {}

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
