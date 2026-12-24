package com.sairo.be.domain.migration.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "원본 열별 처리 결과 대사표. 값이 있는 칸이 어디에 보존됐는지 확인하는 근거다.")
public record ImportPreservationResponse(
    @Schema(description = "실행이 끝난(COMPLETED·FAILED) 이전 건이면 true. 아니면 보존 건수는 비어 있다.")
        boolean executed,
    @Schema(
            description =
                "NOT_EXECUTED, INCOMPLETE_FAILED_ROWS, INCOMPLETE_UNPROCESSED, INCOMPLETE_VALUES_NOT_PRESERVED, INCOMPLETE_LEGACY_UNVERIFIED(이 기능 적용 전에 만든 배치라 원본 열 보존을 확인할 수 없음), IN_PROGRESS,"
                    + " COMPLETE_WITH_EXCLUDED_COLUMNS, COMPLETE_WITH_SKIPPED_DUPLICATES, CANCELLED(취소로 만든 레코드가 지워진 건), COMPLETE 중 하나다. COMPLETE가 아니면 전체 이전 완료로 표시하지 않는다.")
        String completeness,
    long totalRows,
    long succeededRows,
    long failedRows,
    long skippedRows,
    long unprocessedRows,
    List<Column> columns) {

  public record Column(
      String sourceColumn,
      @Schema(
              description =
                  "MAPPED, EXTRA_INFO, EXCLUDED, NOT_PRESERVED(이전 방식 매핑에 항목이 없어 실행 때 보존하지 못한 열)")
          String disposition,
      @Schema(nullable = true, description = "MAPPED일 때 표준 대상 항목. EXTRA_INFO는 메모의 원본 열 블록에 보존된다.")
          String targetField,
      @Schema(nullable = true, description = "EXCLUDED일 때 사유 코드") String excludedReason,
      @Schema(description = "값이 있는 칸의 줄 수") long nonEmptyRows,
      @Schema(nullable = true, description = "값이 있고 저장에 성공한 줄 수. 실행 전에는 null") Long preservedRows,
      @Schema(nullable = true, description = "값이 있는데 보존되지 않은 줄 수(실패·중복 제외·제외된 열). 실행 전에는 null")
          Long notPreservedRows) {}
}
