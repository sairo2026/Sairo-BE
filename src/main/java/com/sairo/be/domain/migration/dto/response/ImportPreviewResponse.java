package com.sairo.be.domain.migration.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;

@Schema(description = "미리보기. 어떤 데이터도 생성하지 않는다.")
public record ImportPreviewResponse(
    List<PreviewRow> rows,
    List<DuplicateWarning> duplicateWarnings,
    Summary summary,
    int page,
    int size,
    long totalElements) {

  public record PreviewRow(
      int sourceRowNumber,
      Map<String, String> sourceValues,
      Map<String, Object> normalizedValues,
      List<UnitConversion> unitConversions,
      List<RelationMatch> relationMatches,
      List<Warning> warnings,
      @Schema(
              description =
                  "NEW, ALREADY_IMPORTED, DUPLICATE_IN_FILE, DUPLICATE_EXISTING 중 하나다."
                      + " NEW가 아니면 실행할 때 새로 만들지 않고 제외한다.")
          String duplicateJudgement,
      @Schema(nullable = true) Long matchedTargetId) {}

  public record UnitConversion(
      String field, String sourceValue, Object targetValue, String ruleCode) {}

  public record RelationMatch(
      String sourceField,
      String targetType,
      @Schema(nullable = true) Long targetId,
      double confidence) {}

  public record Warning(
      String code,
      @Schema(nullable = true) String field,
      String message,
      String severity,
      @Schema(nullable = true, description = "앞자리 0을 되살린 번호처럼 확실할 때만 주는 제안값. 저장하지 않는다.")
          String suggestedValue) {}

  public record DuplicateWarning(
      int sourceRowNumber,
      String sourceSystem,
      String sourceType,
      String sourceId,
      long existingTargetId,
      @Schema(description = "ALREADY_IMPORTED 또는 DUPLICATE_EXISTING") String reason,
      boolean existingArchived) {}

  public record Summary(
      int rowCount,
      int errorRowCount,
      int warningCount,
      @Schema(description = "새로 만들지 않고 제외할 줄 수다. 아래 세 가지 제외 건수의 합이다.") int duplicateCount,
      int relationMatchCount,
      @Schema(description = "오류 없이 새로 만들 줄 수다.") int newCount,
      int alreadyImportedCount,
      int duplicateInFileCount,
      int duplicateExistingCount,
      @Schema(description = "전체 페이지의 신규 반입 가능 행 중 담당자 직접 지정이 필요한 매물이 있는지 여부")
          boolean recoveryManagerRequired,
      @Schema(description = "newCount 가운데 담당자를 정하지 못해 비운 채 저장할 매물 줄 수") int managerUnresolvedCount,
      @Schema(description = "newCount 가운데 거래유형이나 금액을 읽지 못해 거래 조건을 비운 채 저장할 매물 줄 수")
          int dealNotSavedCount,
      @Schema(
              description =
                  "newCount 가운데 계약은 저장하지만 고객을 찾지 못해 '고객 연결 필요'로 남을 줄 수. 고객을 넣고 다시 처리하면 이어진다")
          int customerLinkRequiredCount,
      @Schema(description = "newCount 가운데 원본 고객 번호와 연락처가 없어 당사자 이름만 저장할 계약 줄 수")
          int customerNameOnlyCount) {}
}
