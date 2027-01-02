package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.migration.entity.ImportMappingItem;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.domain.migration.service.parser.ParsedSheet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ImportExtraInfoPreservationTest {

  private final ImportRowNormalizer normalizer = new ImportRowNormalizer();

  private static Map<String, String> raw(String... pairs) {
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      map.put(pairs[i], pairs[i + 1]);
    }
    return map;
  }

  private static ImportLoadedData loaded(
      List<String> headers, List<String[]> items, List<List<String>> rows) {
    List<ImportMappingItem> mappingItems = new ArrayList<>();
    for (String[] item : items) {
      mappingItems.add(ImportMappingItem.of(1L, item[0], item[1], null));
    }
    List<ParsedRow> parsed = new ArrayList<>();
    for (int i = 0; i < rows.size(); i++) {
      parsed.add(new ParsedRow(i + 2, rows.get(i)));
    }
    return new ImportLoadedData(
        null,
        null,
        mappingItems,
        new ParsedSheet("s", rows.size(), headers.size(), headers, parsed));
  }

  @Test
  void 연결되지_않은_열은_원본_열_이름과_값으로_매물_메모에_보존한다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(ImportTargetFields.PROPERTY_NAME, "해든빌", ImportTargetFields.PROPERTY_MEMO, "기존 메모"),
            Map.of(),
            null,
            List.of(
                new ImportExtraValue("비고", "집주인과 협의 필요"),
                new ImportExtraValue("급매", "예"),
                new ImportExtraValue("주차", "2대 가능"),
                new ImportExtraValue("수리 상태", "전체 리모델링")));

    assertThat(row.hasError()).isFalse();
    assertThat(row.values().get(ImportTargetFields.PROPERTY_MEMO))
        .isEqualTo("기존 메모\n\n[이전 자료 원본 열]\n비고: 집주인과 협의 필요\n급매: 예\n주차: 2대 가능\n수리 상태: 전체 리모델링");
  }

  @Test
  void 메모가_연결되지_않았거나_비어_있어도_보존_블록만_만든다() {
    NormalizedRow unmapped =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(ImportTargetFields.CUSTOMER_NAME, "홍길동"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("특이사항", "재방문 고객")));
    NormalizedRow blank =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(ImportTargetFields.CUSTOMER_NAME, "홍길동", ImportTargetFields.CUSTOMER_MEMO, "   "),
            Map.of(),
            null,
            List.of(new ImportExtraValue("특이사항", "재방문 고객")));

    assertThat(unmapped.values().get(ImportTargetFields.CUSTOMER_MEMO))
        .isEqualTo("[이전 자료 원본 열]\n특이사항: 재방문 고객");
    assertThat(blank.values().get(ImportTargetFields.CUSTOMER_MEMO))
        .isEqualTo("[이전 자료 원본 열]\n특이사항: 재방문 고객");
  }

  @Test
  void 보존할_열이_없으면_메모는_그대로_둔다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(ImportTargetFields.CUSTOMER_NAME, "홍길동", ImportTargetFields.CUSTOMER_MEMO, "기존"),
            Map.of(),
            null,
            List.of());

    assertThat(row.values().get(ImportTargetFields.CUSTOMER_MEMO)).isEqualTo("기존");
  }

  @Test
  void 값_0과_아니오와_거래_종료는_빈_값이_아니므로_보존하고_줄바꿈은_들여쓴다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(ImportTargetFields.PROPERTY_NAME, "해든빌"),
            Map.of(),
            null,
            List.of(
                new ImportExtraValue("층수", "0"),
                new ImportExtraValue("엘리베이터", "아니오"),
                new ImportExtraValue("거래상태", "거래 종료"),
                new ImportExtraValue("특이", "첫 줄\r\n둘째 줄")));

    assertThat((String) row.values().get(ImportTargetFields.PROPERTY_MEMO))
        .contains("층수: 0")
        .contains("엘리베이터: 아니오")
        .contains("거래상태: 거래 종료")
        .contains("특이: 첫 줄\n  둘째 줄");
  }

  @Test
  void 합친_메모가_길이를_넘으면_자르지_않고_오류로_막는다() {
    String longValue = "가".repeat(9_990);
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(ImportTargetFields.PROPERTY_NAME, "해든빌", ImportTargetFields.PROPERTY_MEMO, "기존 메모"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("비고", longValue)));

    assertThat(row.hasError()).isTrue();
    assertThat(row.warnings())
        .anyMatch(
            warning ->
                warning.code().equals("EXTRA_INFO_TOO_LONG")
                    && warning.field().equals(ImportTargetFields.PROPERTY_MEMO));
    assertThat(row.values().get(ImportTargetFields.PROPERTY_MEMO)).isEqualTo("기존 메모");
  }

  @Test
  void 보존하려는_열의_주민번호와_계좌번호는_오류로_막고_금액_열의_큰_숫자는_허용한다() {
    NormalizedRow resident =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(ImportTargetFields.CUSTOMER_NAME, "홍길동"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("비고", "900101-1234567")));
    NormalizedRow account =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(ImportTargetFields.PROPERTY_NAME, "해든빌"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("입금 안내", "110-1234-567890")));
    NormalizedRow amount =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(ImportTargetFields.PROPERTY_NAME, "해든빌"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("매매가", "1,200,000,000")));
    NormalizedRow undashedAccount =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(ImportTargetFields.PROPERTY_NAME, "해든빌"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("매매가", "1101234567891")));

    assertThat(resident.warnings()).anyMatch(w -> w.code().equals("EXTRA_INFO_SENSITIVE"));
    assertThat(account.warnings()).anyMatch(w -> w.code().equals("EXTRA_INFO_SENSITIVE"));
    assertThat(amount.hasError()).isFalse();
    assertThat(undashedAccount.warnings()).anyMatch(w -> w.code().equals("EXTRA_INFO_SENSITIVE"));
    assertThat((String) amount.values().get(ImportTargetFields.PROPERTY_MEMO))
        .contains("매매가: 1,200,000,000");
  }

  @Test
  void 저장_제한_정보로_보이는_열_제목과_HTML은_보존하지_않는다() {
    NormalizedRow password =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(ImportTargetFields.CUSTOMER_NAME, "홍길동"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("현관 비밀번호", "1234")));
    NormalizedRow html =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(ImportTargetFields.CUSTOMER_NAME, "홍길동"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("비고", "<script>x</script>")));

    assertThat(password.warnings()).anyMatch(w -> w.code().equals("EXTRA_INFO_SENSITIVE"));
    assertThat(html.warnings()).anyMatch(w -> w.code().equals("EXTRA_INFO_HTML"));
  }

  @Test
  void 매물_메모와_설명에도_민감_번호_검사를_한다() {
    NormalizedRow memo =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_NAME,
                "해든빌",
                ImportTargetFields.PROPERTY_MEMO,
                "입금 110-1234-567890"),
            Map.of());
    NormalizedRow description =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_NAME,
                "해든빌",
                ImportTargetFields.PROPERTY_DESCRIPTION,
                "900101-1234567"),
            Map.of());

    assertThat(memo.warnings()).anyMatch(w -> w.code().equals("SENSITIVE_DATA_DETECTED"));
    assertThat(description.warnings()).anyMatch(w -> w.code().equals("SENSITIVE_DATA_DETECTED"));
  }

  @Test
  void 값이_바뀌거나_버려지는_항목은_원본_값을_메모에_보존한다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_NAME,
                "해든빌",
                ImportTargetFields.MOVE_IN_NEGOTIABLE,
                "협의후결정",
                ImportTargetFields.OCCUPANCY_STATUS,
                "반전세 거주",
                ImportTargetFields.EXCLUSIVE_AREA,
                "84.1234"),
            Map.of(
                ImportTargetFields.MOVE_IN_NEGOTIABLE, "입주 협의",
                ImportTargetFields.OCCUPANCY_STATUS, "점유",
                ImportTargetFields.EXCLUSIVE_AREA, "전용"));

    assertThat((String) row.values().get(ImportTargetFields.PROPERTY_MEMO))
        .contains("입주 협의(원본값): 협의후결정")
        .contains("점유(원본값): 반전세 거주")
        .contains("전용(원본값): 84.1234");
  }

  @Test
  void 여러_열을_메모_항목에_연결하면_열_이름과_함께_모두_합친다() {
    ImportLoadedData data =
        loaded(
            List.of("이름", "비고1", "비고2", "급매", "주차"),
            List.of(
                new String[] {"이름", ImportTargetFields.CUSTOMER_NAME},
                new String[] {"비고1", ImportTargetFields.CUSTOMER_MEMO},
                new String[] {"비고2", ImportTargetFields.CUSTOMER_MEMO},
                new String[] {"급매", ImportTargetFields.EXTRA_INFO},
                new String[] {"주차", ImportTargetFields.EXCLUDED_PREFIX + "NOT_NEEDED"}),
            List.of(List.of("홍길동", "첫 메모", "둘째 메모", "예", "2대"), List.of("김철수", "", "", "", "")));

    Map<String, String> first = data.rawByField(data.sheet().rows().get(0));
    Map<String, String> second = data.rawByField(data.sheet().rows().get(1));

    assertThat(first.get(ImportTargetFields.CUSTOMER_MEMO)).isEqualTo("비고1: 첫 메모\n비고2: 둘째 메모");
    assertThat(second.get(ImportTargetFields.CUSTOMER_MEMO)).isNull();
    assertThat(data.extras(data.sheet().rows().get(0)))
        .containsExactly(new ImportExtraValue("급매", "예"));
    assertThat(data.extras(data.sheet().rows().get(1))).isEmpty();
    assertThat(data.excludedColumns())
        .containsExactly(new ImportLoadedData.ExcludedColumn("주차", "NOT_NEEDED"));
    assertThat(data.columnByField())
        .containsEntry(ImportTargetFields.CUSTOMER_MEMO, "비고1")
        .doesNotContainKey(ImportTargetFields.EXTRA_INFO);
  }

  @Test
  void 단일_열_연결은_원본_값을_그대로_넘긴다() {
    ImportLoadedData data =
        loaded(
            List.of("이름", "메모"),
            List.of(
                new String[] {"이름", ImportTargetFields.CUSTOMER_NAME},
                new String[] {"메모", ImportTargetFields.CUSTOMER_MEMO}),
            List.of(List.of("홍길동", "그대로 둘 메모")));

    assertThat(data.rawByField(data.sheet().rows().get(0)))
        .containsEntry(ImportTargetFields.CUSTOMER_MEMO, "그대로 둘 메모");
  }

  @Test
  void 열_제목_규칙은_저장_제한_열과_금액_열을_가려낸다() {
    assertThat(ImportSensitiveColumns.isSensitiveHeader("주민등록번호")).isTrue();
    assertThat(ImportSensitiveColumns.isSensitiveHeader("카드번호")).isTrue();
    assertThat(ImportSensitiveColumns.isSensitiveHeader("입금 계좌")).isTrue();
    assertThat(ImportSensitiveColumns.isSensitiveHeader("Password")).isTrue();
    assertThat(ImportSensitiveColumns.isSensitiveHeader("비고")).isFalse();
    assertThat(ImportSensitiveColumns.isSensitiveHeader("카드키 여부")).isFalse();
    assertThat(ImportSensitiveColumns.isSensitiveHeader("주민공동시설")).isFalse();
    assertThat(ImportSensitiveColumns.isSensitiveHeader("매물등록번호")).isFalse();
    assertThat(ImportSensitiveColumns.isSensitiveHeader("신용카드 번호")).isTrue();
    assertThat(ImportSensitiveColumns.isAmountLike("보증금")).isTrue();
    assertThat(ImportSensitiveColumns.isAmountLike("메모")).isFalse();
  }

  @Test
  void 매핑에_없는_열은_기존_매핑이어도_보존_또는_제외_항목으로_보완한다() {
    ParsedSheet sheet =
        new ParsedSheet(
            "s",
            1,
            4,
            List.of("이름", "급매", "주민등록번호", "빈열"),
            List.of(new ParsedRow(2, List.of("홍길동", "예", "900101-1234567", ""))));
    List<ImportMappingItem> items =
        List.of(ImportMappingItem.of(1L, "이름", ImportTargetFields.CUSTOMER_NAME, null));

    List<ImportMappingItem> completed =
        ImportFileReader.withImplicitItems(ImportTargetType.CUSTOMER, 1L, items, sheet);

    assertThat(completed)
        .extracting(ImportMappingItem::getSourceColumn, ImportMappingItem::getTargetField)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple("이름", ImportTargetFields.CUSTOMER_NAME),
            org.assertj.core.groups.Tuple.tuple("급매", ImportTargetFields.EXTRA_INFO),
            org.assertj.core.groups.Tuple.tuple("주민등록번호", "EXCLUDED:SENSITIVE"),
            org.assertj.core.groups.Tuple.tuple("빈열", "EXCLUDED:EMPTY"));
    assertThat(ImportFileReader.withImplicitItems(ImportTargetType.CONTRACT, 1L, items, sheet))
        .hasSize(4);
  }

  @Test
  void 금액_열이어도_숫자와_단위가_아닌_값은_민감_번호_검사를_받는다() {
    NormalizedRow account =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(ImportTargetFields.PROPERTY_NAME, "해든빌"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("보증금", "110-1234-567890")));
    NormalizedRow plain =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(ImportTargetFields.PROPERTY_NAME, "해든빌"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("보증금", "1,200,000,000원")));

    assertThat(account.warnings()).anyMatch(w -> w.code().equals("EXTRA_INFO_SENSITIVE"));
    assertThat(plain.hasError()).isFalse();
    assertThat(ImportSensitiveColumns.isPlainAmount("5억 3천만")).isTrue();
    assertThat(ImportSensitiveColumns.isPlainAmount("1234567890-1")).isFalse();
    assertThat(ImportSensitiveColumns.isPlainAmount("1200000000")).isFalse();
  }

  @Test
  void 열_단위_수정값은_해당_열만_바꾸고_표준_항목_수정은_그대로_합친다() {
    ImportLoadedData data =
        loaded(
            List.of("이름", "비고1", "비고2", "급매"),
            List.of(
                new String[] {"이름", ImportTargetFields.CUSTOMER_NAME},
                new String[] {"비고1", ImportTargetFields.CUSTOMER_MEMO},
                new String[] {"비고2", ImportTargetFields.CUSTOMER_MEMO},
                new String[] {"급매", ImportTargetFields.EXTRA_INFO}),
            List.of(List.of("홍길동", "첫 메모", "둘째 메모", "예")));
    ParsedRow row = data.sheet().rows().get(0);
    Map<String, String> corrections =
        Map.of(
            ImportTargetFields.COLUMN_CORRECTION_PREFIX + "비고2",
            "고친 메모",
            ImportTargetFields.COLUMN_CORRECTION_PREFIX + "급매",
            "아니오",
            ImportTargetFields.CUSTOMER_NAME,
            "김철수");

    Map<String, String> raw = data.rawByField(row, corrections);

    assertThat(raw)
        .containsEntry(ImportTargetFields.CUSTOMER_NAME, "김철수")
        .containsEntry(ImportTargetFields.CUSTOMER_MEMO, "비고1: 첫 메모\n비고2: 고친 메모");
    assertThat(data.extras(row, corrections)).containsExactly(new ImportExtraValue("급매", "아니오"));
    assertThat(data.correctableColumns()).containsExactlyInAnyOrder("급매", "비고1", "비고2");
    assertThat(data.columnsOf(ImportTargetFields.CUSTOMER_MEMO)).containsExactly("비고1", "비고2");
  }

  @Test
  void 저장_제한_열은_기존_메모_연결이면_검사에서_막고_값은_가려서_보여준다() {
    ParsedSheet sheet =
        new ParsedSheet(
            "s",
            1,
            4,
            List.of("이름", "고객 카드번호", "일반 열", "비고"),
            List.of(
                new ParsedRow(2, List.of("홍길동", "1234-5678-9012-3456", "값", "110-1234-567890"))));
    List<ImportMappingItem> items =
        List.of(
            ImportMappingItem.of(1L, "이름", ImportTargetFields.CUSTOMER_NAME, null),
            ImportMappingItem.of(1L, "고객 카드번호", ImportTargetFields.CUSTOMER_MEMO, null),
            ImportMappingItem.of(1L, "일반 열", "EXCLUDED:SENSITIVE", null),
            ImportMappingItem.of(1L, "비고", ImportTargetFields.EXTRA_INFO, null));
    ImportLoadedData data = new ImportLoadedData(null, null, items, sheet);

    assertThatThrownBy(data::requireNoSensitiveMapping)
        .isInstanceOf(com.sairo.be.global.error.BusinessException.class);
    assertThat(data.sourceValues(sheet.rows().get(0)))
        .containsEntry("고객 카드번호", ImportLoadedData.HIDDEN_VALUE)
        .containsEntry("일반 열", ImportLoadedData.HIDDEN_VALUE)
        .containsEntry("비고", ImportLoadedData.HIDDEN_VALUE)
        .containsEntry("이름", "홍길동");
  }

  @Test
  void 과거_수정값은_지금_연결된_항목에만_적용한다() {
    ImportLoadedData data =
        loaded(
            List.of("이름", "메모"),
            List.of(
                new String[] {"이름", ImportTargetFields.CUSTOMER_NAME},
                new String[] {"메모", "EXCLUDED:NOT_NEEDED"}),
            List.of(List.of("홍길동", "원본 메모")));

    Map<String, String> raw =
        data.rawByField(
            data.sheet().rows().get(0),
            Map.of(
                ImportTargetFields.CUSTOMER_MEMO,
                "과거에 고친 메모",
                ImportTargetFields.CUSTOMER_NAME,
                "김철수"));

    assertThat(raw)
        .containsEntry(ImportTargetFields.CUSTOMER_NAME, "김철수")
        .doesNotContainKey(ImportTargetFields.CUSTOMER_MEMO);
  }

  @Test
  void 점이나_공백으로_끊은_긴_숫자도_민감_번호로_본다() {
    assertThat(ImportSensitiveColumns.looksSensitive("비고", "0000.0000.0000")).isTrue();
    assertThat(ImportSensitiveColumns.looksSensitive("비고", "1101 2345 6789 1234")).isTrue();
    assertThat(ImportSensitiveColumns.looksSensitive("보증금", "1 200 000 000")).isFalse();
    assertThat(ImportSensitiveColumns.looksSensitive("비고", "12.24 방문 010 1234 5678")).isFalse();
    assertThat(ImportSensitiveColumns.looksSensitive("비고", "연락처 +1 212 555 0123")).isFalse();
    assertThat(ImportSensitiveColumns.looksSensitive("매매가", "125.000.000.000원")).isFalse();
    assertThat(ImportSensitiveColumns.looksSensitive("비고", "방문 가능 호실 101-1203 102-1204")).isFalse();
    assertThat(ImportSensitiveColumns.looksSensitive("비고", "900101.1234567")).isTrue();
    assertThat(ImportSensitiveColumns.looksSensitive("비고", "110 12 345678")).isTrue();
    assertThat(ImportSensitiveColumns.looksSensitive("비고", "2026.12.24")).isFalse();
    assertThat(ImportSensitiveColumns.looksSensitive("비고", "3782 822463 10005")).isTrue();
    assertThat(ImportSensitiveColumns.looksSensitive("비고", "2026.12.24 방문")).isFalse();
    assertThat(ImportSensitiveColumns.looksSensitive("비고", "010 1234 5678")).isFalse();
    assertThat(ImportSensitiveColumns.looksSensitive("보증금", "1,200,000,000원")).isFalse();
  }

  @Test
  void 날짜_칸의_시간_부분은_원본_값으로_메모에_보존한다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_NAME,
                "해든빌",
                ImportTargetFields.MOVE_IN_DATE,
                "2026-12-24 14:30"),
            Map.of(ImportTargetFields.MOVE_IN_DATE, "입주가능일"));

    assertThat(row.hasError()).isFalse();
    assertThat(row.values().get(ImportTargetFields.MOVE_IN_DATE))
        .isEqualTo(java.time.LocalDate.of(2026, 12, 24));
    assertThat((String) row.values().get(ImportTargetFields.PROPERTY_MEMO))
        .contains("입주가능일(원본값): 2026-12-24 14:30");
  }

  @Test
  void 여러_열을_합친_메모도_칸마다_민감_번호를_검사한다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_NAME,
                "해든빌",
                ImportTargetFields.PROPERTY_MEMO,
                "비고1: 첫 메모\n입금 안내: 110 12 345678"),
            Map.of());

    assertThat(row.warnings()).anyMatch(w -> w.code().equals("SENSITIVE_DATA_DETECTED"));
  }

  @Test
  void 평을_제곱미터로_바꾸며_자릿수가_사라지면_원본_값을_메모에_보존한다() {
    NormalizedRow lossy =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_NAME,
                "해든빌",
                ImportTargetFields.EXCLUSIVE_AREA,
                "33.334평"),
            Map.of(ImportTargetFields.EXCLUSIVE_AREA, "전용면적"));
    NormalizedRow exact =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(ImportTargetFields.PROPERTY_NAME, "해든빌", ImportTargetFields.EXCLUSIVE_AREA, "33평"),
            Map.of(ImportTargetFields.EXCLUSIVE_AREA, "전용면적"));

    assertThat((String) lossy.values().get(ImportTargetFields.PROPERTY_MEMO))
        .contains("전용면적(원본값): 33.334평");
    assertThat(exact.values().get(ImportTargetFields.PROPERTY_MEMO)).isNull();
  }

  @Test
  void 관리비_환산에서_소수가_반올림되면_원본_값을_메모에_보존한다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_NAME,
                "해든빌",
                ImportTargetFields.MAINTENANCE_FEE_AMOUNT,
                "12.34567만원"),
            Map.of(ImportTargetFields.MAINTENANCE_FEE_AMOUNT, "관리비"));

    assertThat((String) row.values().get(ImportTargetFields.PROPERTY_MEMO))
        .contains("관리비(원본값): 12.34567만원");
  }

  @Test
  void 평_소수_넷째_자리도_복원되지_않으면_원본을_보존한다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_NAME,
                "해든빌",
                ImportTargetFields.EXCLUSIVE_AREA,
                "33.0001평"),
            Map.of(ImportTargetFields.EXCLUSIVE_AREA, "전용면적"));

    assertThat((String) row.values().get(ImportTargetFields.PROPERTY_MEMO))
        .contains("전용면적(원본값): 33.0001평");
  }

  @Test
  void 추가_정보_칸의_줄마다_민감_번호를_검사하고_주소와_매물명도_검사한다() {
    NormalizedRow extra =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(ImportTargetFields.PROPERTY_NAME, "해든빌"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("비고", "첫 줄\n입금 안내: 110 12 345678")));
    NormalizedRow address =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_NAME,
                "해든빌",
                ImportTargetFields.PROPERTY_ADDRESS,
                "서울 강남구 900101-1234567"),
            Map.of());
    NormalizedRow won =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(ImportTargetFields.CUSTOMER_NAME, "홍길동"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("보증금", "1200000000원")));

    assertThat(extra.warnings()).anyMatch(w -> w.code().equals("EXTRA_INFO_SENSITIVE"));
    assertThat(address.warnings()).anyMatch(w -> w.code().equals("SENSITIVE_DATA_DETECTED"));
    assertThat(won.hasError()).isFalse();
    assertThat((String) won.values().get(ImportTargetFields.CUSTOMER_MEMO))
        .contains("보증금: 1,200,000,000원");
  }

  @Test
  void 줄_제목이_저장_제한_정보이면_값에_숫자가_없어도_막고_표준_번호_항목의_주민번호도_막는다() {
    NormalizedRow secret =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(ImportTargetFields.PROPERTY_NAME, "해든빌"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("비고", "공동현관 비밀번호: abcd!")));
    NormalizedRow sourceId =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(
                ImportTargetFields.CUSTOMER_NAME,
                "홍길동",
                ImportTargetFields.CUSTOMER_SOURCE_ID,
                "900101-1234567"),
            Map.of());
    NormalizedRow precise =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_NAME,
                "해든빌",
                ImportTargetFields.EXCLUSIVE_AREA,
                "84.123456789012㎡"),
            Map.of(ImportTargetFields.EXCLUSIVE_AREA, "전용면적"));

    assertThat(secret.warnings()).anyMatch(w -> w.code().equals("EXTRA_INFO_SENSITIVE"));
    assertThat(sourceId.warnings()).anyMatch(w -> w.code().equals("SENSITIVE_DATA_DETECTED"));
    assertThat(precise.hasError()).isFalse();
    assertThat((String) precise.values().get(ImportTargetFields.PROPERTY_MEMO))
        .contains("전용면적(원본값): 84.123456789012㎡");
  }

  @Test
  void 시스템이_남긴_원본_값_줄도_숫자가_아닌_출처에서는_전체_검사를_받는다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_NAME,
                "해든빌",
                ImportTargetFields.MOVE_IN_DATE,
                "2026-12-24 공동현관 비밀번호: abcd!"),
            Map.of(ImportTargetFields.MOVE_IN_DATE, "입주가능일"));
    NormalizedRow shorthand =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(ImportTargetFields.PROPERTY_NAME, "해든빌"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("공동현관 비번", "1234")));

    assertThat(row.warnings()).anyMatch(w -> w.code().equals("EXTRA_INFO_SENSITIVE"));
    assertThat(shorthand.warnings()).anyMatch(w -> w.code().equals("EXTRA_INFO_SENSITIVE"));
  }

  @Test
  void 계좌이체_여부처럼_번호가_없는_열은_저장_제한으로_보지_않는다() {
    assertThat(ImportSensitiveColumns.isSensitiveHeader("계좌이체 여부")).isFalse();
    assertThat(ImportSensitiveColumns.isSensitiveHeader("계좌번호")).isTrue();
    assertThat(ImportSensitiveColumns.isSensitiveHeader("환불 계좌")).isTrue();
    assertThat(ImportSensitiveColumns.isSensitiveHeader("공동현관 비번")).isTrue();
  }

  @Test
  void 쉼표_없는_만원_단위_금액은_쉼표를_넣어_보존하고_원본_ID의_비밀번호_표기는_막는다() {
    NormalizedRow amount =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(ImportTargetFields.CUSTOMER_NAME, "홍길동"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("매매가", "1200000000")));
    NormalizedRow idSecret =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(
                ImportTargetFields.CUSTOMER_NAME,
                "홍길동",
                ImportTargetFields.CUSTOMER_SOURCE_ID,
                "비밀번호: abcd"),
            Map.of());

    assertThat(amount.hasError()).isFalse();
    assertThat((String) amount.values().get(ImportTargetFields.CUSTOMER_MEMO))
        .contains("매매가: 1,200,000,000");
    assertThat(idSecret.warnings()).anyMatch(w -> w.code().equals("SENSITIVE_DATA_DETECTED"));
    assertThat(ImportSensitiveColumns.isSensitiveHeader("도어락 설치 여부")).isFalse();
    assertThat(ImportSensitiveColumns.isSensitiveHeader("도어락 번호")).isTrue();
  }

  @Test
  void 금액_서식을_넣기_전에_주민번호를_먼저_검사하고_공백만_있는_비번_표기도_막는다() {
    NormalizedRow resident =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(ImportTargetFields.CUSTOMER_NAME, "홍길동"),
            Map.of(),
            null,
            List.of(new ImportExtraValue("매매가", "9001011230000")));
    NormalizedRow spaced =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_NAME,
                "해든빌",
                ImportTargetFields.PROPERTY_MEMO,
                "공동현관 비번 1234"),
            Map.of());

    assertThat(resident.warnings()).anyMatch(w -> w.code().equals("EXTRA_INFO_SENSITIVE"));
    assertThat(spaced.warnings()).anyMatch(w -> w.code().equals("SENSITIVE_DATA_DETECTED"));
    assertThat(ImportSensitiveColumns.isSensitiveHeader("계좌번호 확인 여부")).isFalse();
    assertThat(ImportSensitiveColumns.isSensitiveHeader("현관 비밀번호 변경 여부")).isFalse();
    assertThat(ImportSensitiveColumns.isSensitiveHeader("계좌번호")).isTrue();
    assertThat(ImportSensitiveColumns.looksSensitiveText("비고", "비밀번호 변경 필요")).isFalse();
  }

  @Test
  void 미리보기_열_위치_재사용은_누락과_숨김과_여러_원본_열의_값을_그대로_보존한다() {
    var headers = List.of("번호", "고객", "메모", "비고", "기타", "제외");
    var rows =
        List.of(
            List.of("A1", "고객 가", "첫 줄\n둘째 줄", "방문", "보완", "숨김"),
            List.of("A2", "고객 나", " " + ImportLoadedData.HIDDEN_VALUE + " "),
            List.of("A3"));
    for (boolean merged : List.of(false, true)) {
      var items =
          List.of(
              new String[] {"번호", ImportTargetFields.CUSTOMER_SOURCE_ID},
              new String[] {"고객", ImportTargetFields.CUSTOMER_NAME},
              new String[] {"메모", ImportTargetFields.CUSTOMER_MEMO},
              new String[] {
                "비고", merged ? ImportTargetFields.CUSTOMER_MEMO : ImportTargetFields.EXTRA_INFO
              },
              new String[] {"기타", ImportTargetFields.EXTRA_INFO},
              new String[] {"제외", "EXCLUDED:NOT_NEEDED"},
              new String[] {"없는 열", ImportTargetFields.CUSTOMER_PHONE});
      var data = loaded(headers, items, rows);
      var read = data.previewFields();
      for (ParsedRow row : data.sheet().rows()) {
        assertThat(read.apply(row)).containsExactlyEntriesOf(data.rawByField(row));
      }
      assertThat(read.apply(data.sheet().rows().getFirst())).hasSize(3);
      assertThat(data.extras(data.sheet().rows().getFirst())).hasSize(merged ? 1 : 2);
    }
  }
}
