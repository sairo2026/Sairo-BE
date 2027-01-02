package com.sairo.be.domain.migration.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "헤더 매핑 제안. 규칙 기반 열 제목 일치 점수이며 AI 정확도나 이전 성공률이 아니다. 참고용이다.")
public record ImportMappingSuggestionResponse(
    List<SourceColumn> sourceColumns,
    List<SuggestedMapping> suggestedMappings,
    List<AvailableTargetField> availableTargetFields,
    Capabilities capabilities,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(
            nullable = true,
            allowableValues = {"CUSTOMER", "PROPERTY", "CONTRACT"},
            description = "열 이름이 고른 종류보다 이 종류에 뚜렷이 더 맞으면 온다. 막지는 않으니 화면에서 종류를 확인하게 한다")
        String looksLikeTargetType) {

  public record SourceColumn(
      String name,
      List<String> sampleValues,
      @Schema(nullable = true, description = "표준 항목에 연결된 경우의 대상 항목. 추가 정보 보존·제외는 null이다.")
          String mappedTargetField,
      @Schema(
              description =
                  "MAPPED(표준 항목), EXTRA_INFO(원본 열 이름과 함께 메모에 보존), EXCLUDED(제외). 확정 전에는 서버가 정할 기본 처리다.")
          String disposition,
      @Schema(
              nullable = true,
              description = "EXCLUDED일 때의 사유 코드. EMPTY, DUPLICATE, NOT_NEEDED, SENSITIVE 중 하나다.")
          String excludedReason) {}

  @Schema(
      description =
          "confidence는 열 제목이 규칙과 얼마나 맞는지의 점수(0~1)이며 값 정확도나 이전 성공률이 아니다."
              + " reason은 EXACT, UNIT_STRIPPED, CONTAINS, SIMILAR, WEAK_ALIAS, ROW_NUMBER_LIKE, DUPLICATE_VALUES 중 하나다.")
  public record SuggestedMapping(
      String sourceColumn,
      String targetField,
      double confidence,
      String reason,
      @Schema(description = "true이면 사용자가 연결을 직접 확인해야 한다.") boolean needsConfirmation) {}

  public record AvailableTargetField(String field, String label, String type, boolean required) {}

  @Schema(description = "이 서버가 지원하는 열 처리 방식이다. 없는 값은 지원하지 않는다.")
  public record Capabilities(
      @Schema(description = "미연결 열을 targetField=EXTRA_INFO로 보존할 수 있다. 요청에 없는 열도 서버가 자동으로 보존한다.")
          boolean extraInfo,
      @Schema(description = "열을 targetField=EXCLUDED:사유코드로 제외할 수 있다.") List<String> excludeReasons,
      @Schema(description = "여러 열을 한 대상 항목에 합칠 수 있는 대상 항목이다.") List<String> multiColumnTargets,
      @Schema(description = "추가 정보와 합친 메모에 적용되는 최대 글자 수다.") int memoMaxLength) {}
}
