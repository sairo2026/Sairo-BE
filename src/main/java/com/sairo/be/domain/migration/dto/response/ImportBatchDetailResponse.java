package com.sairo.be.domain.migration.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

@Schema(description = "이전 실행 단위 상세. 시트 목록은 업로드 뒤 다시 읽기 위해 추가한 선택 필드다.")
public record ImportBatchDetailResponse(
    Long batchId,
    String fileName,
    String targetType,
    String status,
    @Schema(nullable = true) Integer rowCount,
    @Schema(nullable = true) Counts counts,
    @Schema(nullable = true) OffsetDateTime executedAt,
    @Schema(nullable = true) OffsetDateTime cancellableUntil,
    @Schema(nullable = true) OffsetDateTime cancelledAt,
    @Schema(nullable = true) String failureReason,
    @Schema(nullable = true) CancelSummary cancelSummary,
    List<ImportSheetResponse> sheets,
    String selectedSheetName,
    Long officeId,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt,
    Long version,
    @Schema(description = "실패했거나 처리하지 못한 줄을 다시 처리할 수 있으면 true") boolean retryable,
    @Schema(nullable = true, description = "가져오기 묶음 번호") Long sessionId,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(
            nullable = true,
            description = "저장했지만 사람이 확인해야 하는 매물 줄. 담당자나 거래 조건을 연결한 파일이 끝나면 온다.")
        NeedsCheck needsCheck) {

  @Schema(description = "counts.succeeded에 들어 있는 줄이다. 한 줄이 두 건수에 모두 들어갈 수 있다.")
  public record NeedsCheck(long managerUnresolved, long dealNotSaved) {}

  @Schema(
      description =
          "total은 파일 행 수이고 succeeded, failed, skippedDuplicate, unprocessed의 합과 같다."
              + " succeeded는 새 레코드를 만든 줄이다.")
  public record Counts(
      long total,
      long succeeded,
      long failed,
      long skippedDuplicate,
      long unprocessed,
      SkippedByReason skippedByReason) {}

  public record SkippedByReason(
      long alreadyImported, long duplicateInFile, long duplicateExisting) {}

  public record CancelSummary(
      int cancelledCount, List<ImportCancelResponse.NotCancelled> notCancelled) {}
}
