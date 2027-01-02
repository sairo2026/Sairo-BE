package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.service.NormalizedRow.RowWarning;
import com.sairo.be.domain.migration.service.NormalizedRow.Severity;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.domain.migration.service.parser.ParsedSheet;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ImportRowNormalizerTest {

  private final ImportRowNormalizer normalizer = new ImportRowNormalizer();

  private static Map<String, String> raw(String... pairs) {
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      map.put(pairs[i], pairs[i + 1]);
    }
    return map;
  }

  private NormalizedRow property(String... pairs) {
    return normalizer.normalize(ImportTargetType.PROPERTY, raw(pairs), Map.of());
  }

  private static RowWarning warning(NormalizedRow row, String code) {
    return row.warnings().stream()
        .filter(item -> item.code().equals(code))
        .findFirst()
        .orElseThrow(() -> new AssertionError(code + " 경고가 없다: " + row.warnings()));
  }

  @Test
  void 도로명과_지번_주소의_명시된_동호를_상세_주소로_분리한다() {
    for (String address : new String[] {"서울특별시 강남구 테스트로 12-3 (테스트)", "경기도 고양시 테스트동 12-3"}) {
      NormalizedRow row = property(ImportTargetFields.PROPERTY_ADDRESS, address + " １０１ 동 ３０３호실");
      assertThat(row.values())
          .containsEntry(ImportTargetFields.PROPERTY_ADDRESS, address)
          .containsEntry(ImportTargetFields.PROPERTY_ADDRESS_DETAIL, "101동 303호");
      assertThat(warning(row, "ADDRESS_UNIT_SEPARATED").severity()).isEqualTo(Severity.WARNING);
    }
  }

  @Test
  void 너무_큰_금액은_넘침으로_음수가_되지_않고_범위_오류로_막는다() {
    for (String amount : new String[] {"99999999999999999999", "9999999999999999999만원"}) {
      NormalizedRow row = property(ImportTargetFields.MAINTENANCE_FEE_AMOUNT, amount);
      assertThat(warning(row, "OUT_OF_RANGE").severity()).isEqualTo(Severity.ERROR);
    }
  }

  @Test
  void 보조_열과_이름이_같은_실제_업무_열을_임의로_버리지_않는다() {
    List<String> headers = List.of("원본 행 번호", "성명", "고치는 방법", "실패 원인", "고치는 방법 (2)");
    ParsedRow row = new ParsedRow(2, List.of("A-1", "이름", "문의", "금액", "협의"));
    ParsedSheet sheet = new ParsedSheet("Sheet1", 1, headers.size(), headers, List.of(row));
    for (int index = 0; index < headers.size(); index++) {
      assertThat(ImportMappingService.implicitTarget(sheet, index))
          .isEqualTo(ImportTargetFields.EXTRA_INFO);
    }
  }

  @Test
  void 입력된_상세_주소와_유닛이_불분명한_주소를_보존한다() {
    String address = "서울 강남구 테스트로 25 101동 101호";
    NormalizedRow existing =
        property(
            ImportTargetFields.PROPERTY_ADDRESS,
            address,
            ImportTargetFields.PROPERTY_ADDRESS_DETAIL,
            "정정된 동·호");
    assertThat(existing.values())
        .containsEntry(ImportTargetFields.PROPERTY_ADDRESS, address)
        .containsEntry(ImportTargetFields.PROPERTY_ADDRESS_DETAIL, "정정된 동·호");

    String ambiguous = "서울 강남구 101동 101호";
    NormalizedRow unresolved = property(ImportTargetFields.PROPERTY_ADDRESS, ambiguous);
    assertThat(unresolved.values())
        .containsEntry(ImportTargetFields.PROPERTY_ADDRESS, ambiguous)
        .doesNotContainKey(ImportTargetFields.PROPERTY_ADDRESS_DETAIL);
  }

  @Test
  void 평_단위_면적은_제곱미터로_바꾸고_변환_내역을_남긴다() {
    NormalizedRow row =
        property(
            ImportTargetFields.PROPERTY_SOURCE_ID, "P1",
            ImportTargetFields.PROPERTY_NAME, "역삼 빌딩",
            ImportTargetFields.EXCLUSIVE_AREA, "30평");

    assertThat(row.values().get(ImportTargetFields.EXCLUSIVE_AREA))
        .isEqualTo(new BigDecimal("99.17"));
    assertThat(row.unitConversions()).hasSize(1);
    assertThat(row.unitConversions().get(0).ruleCode()).isEqualTo("PYEONG_TO_SQM");
    assertThat(row.unitConversions().get(0).sourceValue()).isEqualTo("30평");
    assertThat(row.hasError()).isFalse();
  }

  @Test
  void 열_이름이_py이면_단위_없는_숫자도_평으로_본다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_SOURCE_ID, "P1",
                ImportTargetFields.PROPERTY_NAME, "a",
                ImportTargetFields.EXCLUSIVE_AREA, "30"),
            Map.of(ImportTargetFields.EXCLUSIVE_AREA, "전용면적(py)"));

    assertThat(row.values().get(ImportTargetFields.EXCLUSIVE_AREA))
        .isEqualTo(new BigDecimal("99.17"));
  }

  @Test
  void 위치가_맞지_않는_쉼표와_숫자_사이_공백은_조용히_합치지_않고_오류로_막는다() {
    for (String value : new String[] {"1,23", "1 2", "12,34,5"}) {
      NormalizedRow row = property(ImportTargetFields.EXCLUSIVE_AREA, value);
      assertThat(warning(row, "INVALID_NUMBER").severity()).isEqualTo(Severity.ERROR);
    }
    NormalizedRow upper = property(ImportTargetFields.EXCLUSIVE_AREA, "1,000 M2");
    assertThat(upper.values().get(ImportTargetFields.EXCLUSIVE_AREA))
        .isEqualTo(new BigDecimal("1000"));
    NormalizedRow spaced = property(ImportTargetFields.MAINTENANCE_FEE_AMOUNT, "1,500만 원");
    assertThat(spaced.values().get(ImportTargetFields.MAINTENANCE_FEE_AMOUNT))
        .isEqualTo(15_000_000L);
    NormalizedRow grouped = property(ImportTargetFields.MAINTENANCE_FEE_AMOUNT, "1,500,000원");
    assertThat(grouped.values().get(ImportTargetFields.MAINTENANCE_FEE_AMOUNT))
        .isEqualTo(1_500_000L);
  }

  @Test
  void 열_이름이_평이면_단위_없는_숫자도_평으로_본다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_SOURCE_ID, "P1",
                ImportTargetFields.PROPERTY_NAME, "a",
                ImportTargetFields.SUPPLY_AREA, "10",
                ImportTargetFields.COMMON_AREA, "4"),
            Map.of(
                ImportTargetFields.SUPPLY_AREA,
                "공급면적(평)",
                ImportTargetFields.COMMON_AREA,
                "공용면적(평)"));

    assertThat(row.values().get(ImportTargetFields.SUPPLY_AREA)).isEqualTo(new BigDecimal("33.06"));
    assertThat(row.values().get(ImportTargetFields.COMMON_AREA)).isEqualTo(new BigDecimal("13.22"));
    assertThat(row.unitConversions()).hasSize(2);
  }

  @Test
  void 제곱미터_표기와_소수_셋째_자리는_그대로_읽거나_반올림하고_경고한다() {
    NormalizedRow row =
        property(
            ImportTargetFields.PROPERTY_SOURCE_ID, "P1",
            ImportTargetFields.PROPERTY_NAME, "a",
            ImportTargetFields.EXCLUSIVE_AREA, "84.987㎡",
            ImportTargetFields.LAND_AREA, "1,200 m2");

    assertThat(row.values().get(ImportTargetFields.EXCLUSIVE_AREA))
        .isEqualTo(new BigDecimal("84.99"));
    assertThat(warning(row, "AREA_ROUNDED").severity()).isEqualTo(Severity.WARNING);
    assertThat(row.values().get(ImportTargetFields.LAND_AREA)).isEqualTo(new BigDecimal("1200"));
    assertThat(row.unitConversions()).isEmpty();
  }

  @Test
  void 숫자로_읽을_수_없는_면적과_0_면적은_오류다() {
    NormalizedRow row =
        property(
            ImportTargetFields.PROPERTY_SOURCE_ID, "P1",
            ImportTargetFields.PROPERTY_NAME, "a",
            ImportTargetFields.EXCLUSIVE_AREA, "넓음",
            ImportTargetFields.LAND_AREA, "0");

    assertThat(warning(row, "INVALID_NUMBER").severity()).isEqualTo(Severity.ERROR);
    assertThat(warning(row, "OUT_OF_RANGE").field()).isEqualTo(ImportTargetFields.LAND_AREA);
    assertThat(row.hasError()).isTrue();
  }

  @Test
  void 관리비는_만원_단위를_원으로_바꾼다() {
    NormalizedRow row =
        property(
            ImportTargetFields.PROPERTY_SOURCE_ID, "P1",
            ImportTargetFields.PROPERTY_NAME, "a",
            ImportTargetFields.MAINTENANCE_FEE_AMOUNT, "5만원");

    assertThat(row.values().get(ImportTargetFields.MAINTENANCE_FEE_AMOUNT)).isEqualTo(50_000L);
    assertThat(row.unitConversions().get(0).ruleCode()).isEqualTo("MAN_WON_TO_WON");

    NormalizedRow won =
        property(
            ImportTargetFields.PROPERTY_SOURCE_ID, "P2",
            ImportTargetFields.PROPERTY_NAME, "a",
            ImportTargetFields.MAINTENANCE_FEE_AMOUNT, "120,000원");
    assertThat(won.values().get(ImportTargetFields.MAINTENANCE_FEE_AMOUNT)).isEqualTo(120_000L);
    assertThat(won.unitConversions()).isEmpty();
  }

  @Test
  void 날짜는_여러_표기를_읽고_없는_날짜는_오류다() {
    for (String text :
        new String[] {"2026-03-05", "2026.3.5", "2026/03/05", "20260305", "2026년 3월 5일"}) {
      NormalizedRow row =
          property(
              ImportTargetFields.PROPERTY_SOURCE_ID, "P1",
              ImportTargetFields.PROPERTY_NAME, "a",
              ImportTargetFields.MOVE_IN_DATE, text);
      assertThat(row.values().get(ImportTargetFields.MOVE_IN_DATE))
          .as(text)
          .isEqualTo(LocalDate.of(2026, 3, 5));
    }
    NormalizedRow bad =
        property(
            ImportTargetFields.PROPERTY_SOURCE_ID, "P1",
            ImportTargetFields.PROPERTY_NAME, "a",
            ImportTargetFields.MOVE_IN_DATE, "2026-02-30");
    assertThat(warning(bad, "INVALID_DATE").severity()).isEqualTo(Severity.ERROR);
  }

  @Test
  void 입주일_협의와_입주_가능일을_함께_쓰면_오류다() {
    NormalizedRow row =
        property(
            ImportTargetFields.PROPERTY_SOURCE_ID, "P1",
            ImportTargetFields.PROPERTY_NAME, "a",
            ImportTargetFields.MOVE_IN_DATE, "2026-03-05",
            ImportTargetFields.MOVE_IN_NEGOTIABLE, "Y");

    assertThat(warning(row, "MOVE_IN_CONFLICT").severity()).isEqualTo(Severity.ERROR);
  }

  @Test
  void 점유상태는_한글_표기를_코드로_바꾸고_모르는_값은_미상과_경고로_처리한다() {
    NormalizedRow vacant =
        property(
            ImportTargetFields.PROPERTY_SOURCE_ID, "P1",
            ImportTargetFields.PROPERTY_NAME, "a",
            ImportTargetFields.OCCUPANCY_STATUS, "공실");
    assertThat(vacant.values().get(ImportTargetFields.OCCUPANCY_STATUS)).isEqualTo("VACANT");

    NormalizedRow unknown =
        property(
            ImportTargetFields.PROPERTY_SOURCE_ID, "P2",
            ImportTargetFields.PROPERTY_NAME, "a",
            ImportTargetFields.OCCUPANCY_STATUS, "이상한 값");
    assertThat(unknown.values().get(ImportTargetFields.OCCUPANCY_STATUS)).isEqualTo("UNKNOWN");
    assertThat(warning(unknown, "UNKNOWN_OCCUPANCY_VALUE").severity()).isEqualTo(Severity.WARNING);
  }

  @Test
  void 고객명이_비면_오류이고_숫자가_7자_미만인_고객_연락처도_오류다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(
                ImportTargetFields.CUSTOMER_SOURCE_ID, "1",
                ImportTargetFields.CUSTOMER_NAME, " ",
                ImportTargetFields.CUSTOMER_PHONE, "02-123",
                ImportTargetFields.CUSTOMER_IS_CORPORATION, "법인"),
            Map.of());

    assertThat(warning(row, "REQUIRED_VALUE_MISSING").field())
        .isEqualTo(ImportTargetFields.CUSTOMER_NAME);
    assertThat(warning(row, "INVALID_PHONE_FORMAT").severity()).isEqualTo(Severity.ERROR);
    assertThat(row.values().get(ImportTargetFields.CUSTOMER_IS_CORPORATION)).isEqualTo(true);
    assertThat(row.values().get(ImportTargetFields.CUSTOMER_PHONE)).isEqualTo("02-123");
    assertThat(row.sourceId()).isEqualTo("1");
  }

  @Test
  void 원본_번호가_비어_있으면_오류_없이_자동_번호를_붙이고_화면에는_보이지_않는다() {
    String auto = ImportTargetFields.autoSourceId(7L, 3);
    NormalizedRow blank =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(
                ImportTargetFields.CUSTOMER_SOURCE_ID, " ",
                ImportTargetFields.CUSTOMER_NAME, "홍길동"),
            Map.of(),
            auto);
    NormalizedRow unmapped =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(ImportTargetFields.CUSTOMER_NAME, "홍길동"),
            Map.of(),
            auto);

    for (NormalizedRow row : new NormalizedRow[] {blank, unmapped}) {
      assertThat(row.hasError()).isFalse();
      assertThat(row.sourceId()).isEqualTo(auto);
      assertThat(row.displaySourceId()).isNull();
    }
    assertThat(auto).isEqualTo(ImportTargetFields.autoSourceId(7L, 3));
    assertThat(auto).isNotEqualTo(ImportTargetFields.autoSourceId(7L, 4));
  }

  @Test
  void 원본_번호가_있으면_그대로_쓰고_자동_번호_접두어는_예약값으로_거절한다() {
    String auto = ImportTargetFields.autoSourceId(7L, 3);
    NormalizedRow given =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_SOURCE_ID, "P-1",
                ImportTargetFields.PROPERTY_NAME, "해든빌"),
            Map.of(),
            auto);
    NormalizedRow reserved =
        normalizer.normalize(
            ImportTargetType.PROPERTY,
            raw(
                ImportTargetFields.PROPERTY_SOURCE_ID,
                auto,
                ImportTargetFields.PROPERTY_NAME,
                "해든빌"),
            Map.of(),
            "SAIRO-AUTO-9-9");

    assertThat(given.sourceId()).isEqualTo("P-1");
    assertThat(given.displaySourceId()).isEqualTo("P-1");
    assertThat(warning(reserved, "RESERVED_SOURCE_ID").severity()).isEqualTo(Severity.ERROR);
  }

  @Test
  void 숫자가_7자_이상이면_유선_국제_번호도_형식_경고_없이_받는다() {
    for (String phone : new String[] {"02-1234-5678", "+82 (2) 123-4567", "1234567"}) {
      NormalizedRow row =
          normalizer.normalize(
              ImportTargetType.CUSTOMER,
              raw(
                  ImportTargetFields.CUSTOMER_SOURCE_ID, "1",
                  ImportTargetFields.CUSTOMER_NAME, "홍길동",
                  ImportTargetFields.CUSTOMER_PHONE, phone,
                  ImportTargetFields.CUSTOMER_IS_CORPORATION, "개인"),
              Map.of());

      assertThat(row.hasError()).as(phone).isFalse();
      assertThat(row.values().get(ImportTargetFields.CUSTOMER_PHONE)).as(phone).isEqualTo(phone);
    }
  }

  @Test
  void 숫자가_없는_연락처와_부호만_있는_연락처는_오류다() {
    for (String phone : new String[] {"---", "전화번호없음", "+(  )"}) {
      NormalizedRow row =
          normalizer.normalize(
              ImportTargetType.CUSTOMER,
              raw(
                  ImportTargetFields.CUSTOMER_SOURCE_ID, "1",
                  ImportTargetFields.CUSTOMER_NAME, "홍길동",
                  ImportTargetFields.CUSTOMER_SECONDARY_PHONE, phone,
                  ImportTargetFields.CUSTOMER_IS_CORPORATION, "개인"),
              Map.of());

      assertThat(row.hasError()).as(phone).isTrue();
      assertThat(warning(row, "INVALID_PHONE_FORMAT").field())
          .isEqualTo(ImportTargetFields.CUSTOMER_SECONDARY_PHONE);
    }
  }

  @Test
  void 휴대폰_번호는_하이픈_형식으로_정규화한다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(
                ImportTargetFields.CUSTOMER_SOURCE_ID, "C1",
                ImportTargetFields.CUSTOMER_NAME, "홍길동",
                ImportTargetFields.CUSTOMER_PHONE, "01012345678"),
            Map.of());

    assertThat(row.values().get(ImportTargetFields.CUSTOMER_PHONE)).isEqualTo("010-1234-5678");
    assertThat(row.hasError()).isFalse();
    assertThat(row.warnings()).isEmpty();
  }

  @Test
  void 이메일_형식_민감_번호_HTML은_저장_때_실패하므로_미리보기에서_오류다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(
                ImportTargetFields.CUSTOMER_SOURCE_ID, "C1",
                ImportTargetFields.CUSTOMER_NAME, "<b>홍길동</b>",
                ImportTargetFields.CUSTOMER_EMAIL, "abc",
                ImportTargetFields.CUSTOMER_MEMO, "주민번호 900101-1234567"),
            Map.of());

    assertThat(warning(row, "HTML_NOT_ALLOWED").field())
        .isEqualTo(ImportTargetFields.CUSTOMER_NAME);
    assertThat(warning(row, "INVALID_EMAIL_FORMAT").severity()).isEqualTo(Severity.ERROR);
    assertThat(warning(row, "SENSITIVE_DATA_DETECTED").field())
        .isEqualTo(ImportTargetFields.CUSTOMER_MEMO);
    assertThat(row.errorSummary()).contains("HTML_NOT_ALLOWED").contains("INVALID_EMAIL_FORMAT");
  }

  @Test
  void 너무_긴_값은_오류다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(
                ImportTargetFields.CUSTOMER_SOURCE_ID,
                "C1",
                ImportTargetFields.CUSTOMER_NAME,
                "가".repeat(101)),
            Map.of());

    assertThat(warning(row, "VALUE_TOO_LONG").severity()).isEqualTo(Severity.ERROR);
  }

  @Test
  void 매핑되지_않은_항목은_정규화_값에_넣지_않고_빈_값은_null로_둔다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(
                ImportTargetFields.CUSTOMER_SOURCE_ID, "C1",
                ImportTargetFields.CUSTOMER_NAME, "홍길동",
                ImportTargetFields.CUSTOMER_MEMO, " "),
            Map.of());

    assertThat(row.values())
        .containsOnlyKeys(
            ImportTargetFields.CUSTOMER_SOURCE_ID,
            ImportTargetFields.CUSTOMER_NAME,
            ImportTargetFields.CUSTOMER_MEMO);
    assertThat(row.values().get(ImportTargetFields.CUSTOMER_MEMO)).isNull();
  }

  private NormalizedRow customerWithPhone(String phone) {
    return normalizer.normalize(
        ImportTargetType.CUSTOMER,
        raw(
            ImportTargetFields.CUSTOMER_SOURCE_ID, "1",
            ImportTargetFields.CUSTOMER_NAME, "홍길동",
            ImportTargetFields.CUSTOMER_PHONE, phone,
            ImportTargetFields.CUSTOMER_IS_CORPORATION, "개인"),
        Map.of());
  }

  @Test
  void 앞_0이_빠진_휴대전화는_바꾸지_않고_원본_서식을_고치도록_안내하는_오류다() {
    for (String phone :
        new String[] {"101234567", "10-123-4567", "10 123 4567", "(10) 123-4567", "161234567"}) {
      NormalizedRow row = customerWithPhone(phone);
      assertThat(warning(row, "PHONE_LEADING_ZERO_MISSING").severity()).isEqualTo(Severity.ERROR);
      assertThat(row.values().get(ImportTargetFields.CUSTOMER_PHONE)).as(phone).isEqualTo(phone);
      assertThat(row.warnings().stream().map(RowWarning::code))
          .as(phone)
          .doesNotContain("SENSITIVE_DATA_DETECTED");
    }
  }

  @Test
  void 열자리_앞_0_없는_휴대전화는_하나의_오류로_전화번호_확인과_민감_번호_제거를_함께_안내한다() {
    for (String phone :
        new String[] {
          "1012345678", "10-1234-5678", "10 1234 5678", "(10) 1234-5678", "1112345678"
        }) {
      NormalizedRow row = customerWithPhone(phone);
      assertThat(row.hasError()).as(phone).isTrue();
      assertThat(row.warnings().stream().map(RowWarning::code))
          .as(phone)
          .containsExactly("PHONE_LEADING_ZERO_MISSING");
      RowWarning warning = warning(row, "PHONE_LEADING_ZERO_MISSING");
      assertThat(warning.severity()).isEqualTo(Severity.ERROR);
      assertThat(warning.message()).contains("원본과 대조해").contains("주민등록번호·카드번호").contains("지워 주세요");
      assertThat(row.values().get(ImportTargetFields.CUSTOMER_PHONE)).as(phone).isEqualTo(phone);
    }
  }

  @Test
  void 민감_번호_경고는_올리지_말고_지운_뒤_다시_올리도록_안내하고_값은_담지_않는다() {
    NormalizedRow row = customerWithPhone("900101-1234567");
    RowWarning warning = warning(row, "SENSITIVE_DATA_DETECTED");
    assertThat(warning.severity()).isEqualTo(Severity.ERROR);
    assertThat(warning.message())
        .contains("주민등록번호·카드번호 같은 민감 번호가 감지됐습니다")
        .contains("올리지 마세요")
        .contains("숫자를 지워 주세요")
        .contains("이전 전이면 파일을 고쳐 다시 올리고")
        .contains("'실패한 줄 다시 처리'")
        .contains("이 줄을 고치기 전에는 이전되지 않습니다")
        .doesNotContain("1234567");
  }

  @Test
  void 아홉자리_앞_0_없는_휴대전화_안내는_민감_번호_문구를_넣지_않고_원본_대조를_안내한다() {
    RowWarning warning = warning(customerWithPhone("101234567"), "PHONE_LEADING_ZERO_MISSING");
    assertThat(warning.message()).contains("원본과 대조해").doesNotContain("주민등록번호");
  }

  @Test
  void 보조_전화도_같은_규칙을_쓰고_전화가_아닌_항목은_바꾸지_않는다() {
    NormalizedRow row =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            raw(
                ImportTargetFields.CUSTOMER_SOURCE_ID, "101234567",
                ImportTargetFields.CUSTOMER_NAME, "홍길동",
                ImportTargetFields.CUSTOMER_SECONDARY_PHONE, "101234567",
                ImportTargetFields.CUSTOMER_IS_CORPORATION, "개인"),
            Map.of());
    assertThat(warning(row, "PHONE_LEADING_ZERO_MISSING").field())
        .isEqualTo(ImportTargetFields.CUSTOMER_SECONDARY_PHONE);
    assertThat(row.sourceId()).isEqualTo("101234567");
    assertThat(row.warnings().stream().map(RowWarning::field))
        .doesNotContain(ImportTargetFields.CUSTOMER_SOURCE_ID);
  }

  @Test
  void 앞_0이_있는_휴대전화는_경고_없이_정규화한다() {
    for (String phone : new String[] {"01012345678", "010-1234-5678"}) {
      NormalizedRow row = customerWithPhone(phone);
      assertThat(row.warnings()).as(phone).isEmpty();
      assertThat(row.values().get(ImportTargetFields.CUSTOMER_PHONE))
          .as(phone)
          .isEqualTo("010-1234-5678");
    }
  }

  @Test
  void 내선은_번호에_붙이지_않고_원본을_메모에_남겨_확인하게_한다() {
    Map<String, String> numbers =
        Map.of(
            "02-1234-5678 내선 123", "02-1234-5678",
            "02-123-4567(내선12)", "02-123-4567",
            "(02) 123-4567 ext. 12", "(02) 123-4567",
            "0311234567#3", "0311234567",
            "1588-1234 내선번호: 7", "1588-1234",
            "02-123-4567(12)", "02-123-4567",
            "031-1234-5678-12", "031-1234-5678",
            "01012345678 내선 1", "010-1234-5678");
    numbers.forEach(
        (raw, number) -> {
          NormalizedRow row = customerWithPhone(raw);
          assertThat(row.hasError()).as(raw).isFalse();
          assertThat(warning(row, "PHONE_EXTENSION_SEPARATED").severity())
              .isEqualTo(Severity.WARNING);
          assertThat(row.values().get(ImportTargetFields.CUSTOMER_PHONE)).as(raw).isEqualTo(number);
          assertThat((String) row.values().get(ImportTargetFields.CUSTOMER_MEMO))
              .as(raw)
              .contains(raw);
          assertThat(ImportLoadedData.shown("연락처", ImportTargetFields.CUSTOMER_PHONE, raw))
              .isEqualTo(raw);
        });
    for (String raw : List.of("02-1234-5678", "0505-123-4567", "+82-2-1234-5678")) {
      assertThat(customerWithPhone(raw).warnings()).as(raw).isEmpty();
    }
    for (String raw : List.of("02-1234-5678~9", "내선 12", "900101-1234567 내선 1")) {
      assertThat(customerWithPhone(raw).hasError()).as(raw).isTrue();
    }
  }

  @Test
  void 앞자리_0은_10으로_시작하는_열_자리일_때만_제안한다() {
    for (String raw : List.of("1012345678", "10-1234-5678", "(10) 1234-5678")) {
      assertThat(ImportRowResultService.suggestion(ImportTargetFields.CUSTOMER_PHONE, raw))
          .as(raw)
          .isEqualTo("010-1234-5678");
    }
    for (String raw :
        List.of("101234567", "1112345678", "1612345678", "104-81-12345", "01012345678", "")) {
      assertThat(ImportRowResultService.suggestion(ImportTargetFields.CUSTOMER_PHONE, raw))
          .as(raw)
          .isNull();
    }
    assertThat(ImportRowResultService.suggestion(ImportTargetFields.CUSTOMER_NAME, "1012345678"))
        .isNull();
  }

  @Test
  void 지역번호_앞_0이_빠졌을_수_있는_번호는_바꾸지_않고_경고만_남긴다() {
    for (String phone : new String[] {"212345678", "311234567"}) {
      NormalizedRow row = customerWithPhone(phone);
      assertThat(row.hasError()).as(phone).isFalse();
      assertThat(row.values().get(ImportTargetFields.CUSTOMER_PHONE)).as(phone).isEqualTo(phone);
      assertThat(warning(row, "PHONE_LEADING_ZERO_SUSPECTED").severity())
          .isEqualTo(Severity.WARNING);
    }
    for (String phone : new String[] {"1234567", "02-1234-5678"}) {
      assertThat(customerWithPhone(phone).warnings()).as(phone).isEmpty();
    }
  }

  @Test
  void 열자리_이상의_앞_0_없는_지역번호_숫자는_계좌번호와_구분할_수_없어_기존처럼_오류다() {
    for (String phone : new String[] {"2123456789", "3112345678"}) {
      NormalizedRow row = customerWithPhone(phone);
      assertThat(warning(row, "SENSITIVE_DATA_DETECTED").severity()).isEqualTo(Severity.ERROR);
    }
  }
}
