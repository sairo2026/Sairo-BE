package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.service.HeaderMappingSuggester.Suggestion;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.domain.migration.service.parser.ParsedSheet;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ImportSuggestionRefinerTest {

  private final RuleBasedHeaderMappingSuggester suggester = new RuleBasedHeaderMappingSuggester();

  private static ParsedSheet sheet(List<String> headers, List<List<String>> rows) {
    List<ParsedRow> parsed = new ArrayList<>();
    for (int i = 0; i < rows.size(); i++) {
      parsed.add(new ParsedRow(i + 2, rows.get(i)));
    }
    return new ParsedSheet("s", rows.size(), headers.size(), headers, parsed);
  }

  private List<Suggestion> refined(ImportTargetType type, ParsedSheet sheet) {
    return ImportSuggestionRefiner.refine(suggester.suggest(type, sheet.headers()), sheet);
  }

  private static Suggestion find(List<Suggestion> list, String column) {
    return list.stream()
        .filter(item -> item.sourceColumn().equals(column))
        .findFirst()
        .orElse(null);
  }

  @Test
  void 제안마다_근거와_확인_필요_여부를_돌려준다() {
    List<Suggestion> list =
        suggester.suggest(
            ImportTargetType.PROPERTY, List.of("매물명", "관리비(만원)", "건물주소재지", "비고", "소재지명칭"));

    assertThat(find(list, "매물명").reason()).isEqualTo("EXACT");
    assertThat(find(list, "매물명").needsConfirmation()).isFalse();
    assertThat(find(list, "관리비(만원)").reason()).isEqualTo("UNIT_STRIPPED");
    assertThat(find(list, "관리비(만원)").needsConfirmation()).isFalse();
    assertThat(find(list, "비고").reason()).isEqualTo("WEAK_ALIAS");
    assertThat(find(list, "비고").needsConfirmation()).isTrue();
  }

  @Test
  void 번호_열이_1부터_이어지는_행_번호처럼_보이면_원본_ID_확정을_막고_확인을_요구한다() {
    ParsedSheet sheet =
        sheet(
            List.of("매물번호", "매물명"),
            List.of(List.of("1", "가"), List.of("2", "나"), List.of("3", "다")));

    List<Suggestion> list = refined(ImportTargetType.PROPERTY, sheet);

    assertThat(find(list, "매물번호").reason()).isEqualTo("ROW_NUMBER_LIKE");
    assertThat(find(list, "매물번호").needsConfirmation()).isTrue();
    assertThat(find(list, "매물명").needsConfirmation()).isFalse();
  }

  @Test
  void 약한_이름의_번호_열이_행_번호처럼_보이면_제안하지_않는다() {
    ParsedSheet sheet =
        sheet(
            List.of("번호", "성명"), List.of(List.of("1", "홍"), List.of("2", "김"), List.of("3", "박")));

    List<Suggestion> list = refined(ImportTargetType.CUSTOMER, sheet);

    assertThat(find(list, "번호")).isNull();
    assertThat(find(list, "성명")).isNotNull();
  }

  @Test
  void 중복된_원본_ID_값은_확인을_요구하고_고유한_값은_그대로_둔다() {
    ParsedSheet duplicated =
        sheet(
            List.of("고객번호", "성명"),
            List.of(List.of("C-1", "홍"), List.of("C-1", "김"), List.of("C-2", "박")));
    ParsedSheet unique =
        sheet(
            List.of("고객번호", "성명"),
            List.of(List.of("C-1", "홍"), List.of("C-2", "김"), List.of("C-3", "박")));

    Suggestion dup = find(refined(ImportTargetType.CUSTOMER, duplicated), "고객번호");
    Suggestion ok = find(refined(ImportTargetType.CUSTOMER, unique), "고객번호");

    assertThat(dup.reason()).isEqualTo("DUPLICATE_VALUES");
    assertThat(dup.needsConfirmation()).isTrue();
    assertThat(ok.reason()).isEqualTo("EXACT");
    assertThat(ok.needsConfirmation()).isFalse();
  }

  @Test
  void 순번_판정은_1에서_시작하고_빠짐없이_이어질_때만_한다() {
    assertThat(ImportSuggestionRefiner.isSequentialNumbers(List.of("1", "2", "3"))).isTrue();
    assertThat(ImportSuggestionRefiner.isSequentialNumbers(List.of("3", "1", "2"))).isTrue();
    assertThat(ImportSuggestionRefiner.isSequentialNumbers(List.of("1001", "1002"))).isFalse();
    assertThat(ImportSuggestionRefiner.isSequentialNumbers(List.of("1", "3"))).isFalse();
    assertThat(ImportSuggestionRefiner.isSequentialNumbers(List.of("1", "1"))).isFalse();
    assertThat(ImportSuggestionRefiner.isSequentialNumbers(List.of("A-1", "A-2"))).isFalse();
    assertThat(ImportSuggestionRefiner.isSequentialNumbers(List.of("1"))).isFalse();
  }
}
