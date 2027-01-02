package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.migration.service.NormalizedRow.Severity;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class UnresolvedManagerMemoTest {

  private static NormalizedRow unresolved(String memo) {
    Map<String, Object> values = new LinkedHashMap<>();
    values.put(ImportTargetFields.PROPERTY_MEMO, memo);
    values.put(ImportTargetFields.PROPERTY_MANAGER_NAME, "합성담당");
    return ImportRowNormalizer.withoutManager(
        new NormalizedRow(values, List.of(), List.of(), "P-1"),
        "합성담당",
        "MANAGER_NOT_FOUND",
        "이 이름의 직원을 찾지 못했습니다.");
  }

  private static Object memo(NormalizedRow row) {
    return row.values().get(ImportTargetFields.PROPERTY_MEMO);
  }

  @Test
  void 메모가_없으면_제목과_이름을_새로_적고_있으면_뒤에_붙인다() {
    assertThat(memo(unresolved(null))).isEqualTo("[이전 자료 원본 열]\n담당자(원본값): 합성담당");
    assertThat(memo(unresolved("남향"))).isEqualTo("남향\n\n[이전 자료 원본 열]\n담당자(원본값): 합성담당");
    assertThat(memo(unresolved("남향\n\n[이전 자료 원본 열]\n층: 3")))
        .isEqualTo("남향\n\n[이전 자료 원본 열]\n층: 3\n담당자(원본값): 합성담당");
    assertThat(unresolved(null).managerIssue()).isEqualTo("MANAGER_NOT_FOUND");
    assertThat(unresolved(null).hasError()).isFalse();
  }

  @Test
  void 메모에_자리가_없으면_자르지_않고_그_줄을_실패로_남긴다() {
    NormalizedRow row = unresolved("가".repeat(10_000));

    assertThat(row.warnings())
        .singleElement()
        .satisfies(
            issue -> {
              assertThat(issue.code()).isEqualTo("EXTRA_INFO_TOO_LONG");
              assertThat(issue.severity()).isEqualTo(Severity.ERROR);
            });
    assertThat(memo(row)).isEqualTo("가".repeat(10_000));
    assertThat(row.managerIssue()).isNull();
  }
}
