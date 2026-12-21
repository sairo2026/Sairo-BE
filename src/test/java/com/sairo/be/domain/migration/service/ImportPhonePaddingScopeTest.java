package com.sairo.be.domain.migration.service;

import static com.sairo.be.support.SpreadsheetFixtures.row;
import static com.sairo.be.support.SpreadsheetFixtures.sheets;
import static com.sairo.be.support.SpreadsheetFixtures.xls;
import static com.sairo.be.support.SpreadsheetFixtures.xlsx;
import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.migration.entity.ImportMappingItem;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.domain.migration.service.parser.ParsedSheet;
import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.support.SpreadsheetFixtures.FormattedNumber;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ImportPhonePaddingScopeTest {

  private final ImportRowNormalizer normalizer = new ImportRowNormalizer();

  private static ImportMappingItem item(String column, String field) {
    return ImportMappingItem.of(1L, column, field, BigDecimal.ONE);
  }

  private static ImportLoadedData loaded(
      byte[] content, String fileName, ImportMappingItem... items) {
    ParsedSheet sheet =
        SpreadsheetParser.parse(content, fileName, fileName.endsWith(".csv") ? "Sheet1" : "S")
            .sheets()
            .get(0);
    return new ImportLoadedData(null, null, List.of(items), sheet);
  }

  private static List<Object> customerRow() {
    return row(
        new FormattedNumber(123, "0000000"),
        "홍길동",
        new FormattedNumber(1012345678d, "00000000000"),
        new FormattedNumber(1087654321d, "000-0000-0000"));
  }

  private static ImportMappingItem[] customerItems() {
    return new ImportMappingItem[] {
      item("원본ID", ImportTargetFields.CUSTOMER_SOURCE_ID),
      item("이름", ImportTargetFields.CUSTOMER_NAME),
      item("연락처", ImportTargetFields.CUSTOMER_PHONE),
      item("보조", ImportTargetFields.CUSTOMER_SECONDARY_PHONE)
    };
  }

  private static List<Object> propertyRow() {
    return row(
        new FormattedNumber(123, "0000000"),
        "테스트 빌딩",
        new FormattedNumber(12345, "000-000"),
        new FormattedNumber(84, "0000"));
  }

  private static ImportMappingItem[] propertyItems() {
    return new ImportMappingItem[] {
      item("매물번호", ImportTargetFields.PROPERTY_SOURCE_ID),
      item("매물명", ImportTargetFields.PROPERTY_NAME),
      item("관리비", ImportTargetFields.MAINTENANCE_FEE_AMOUNT),
      item("전용면적", ImportTargetFields.EXCLUSIVE_AREA)
    };
  }

  private void assertCustomer(ImportLoadedData data) {
    ParsedRow parsed = data.sheet().rows().get(0);

    Map<String, String> raw = data.rawByField(parsed);
    NormalizedRow normalized =
        normalizer.normalize(ImportTargetType.CUSTOMER, raw, data.columnByField());

    assertThat(raw.get(ImportTargetFields.CUSTOMER_SOURCE_ID)).isEqualTo("123");
    assertThat(raw.get(ImportTargetFields.CUSTOMER_PHONE)).isEqualTo("01012345678");
    assertThat(raw.get(ImportTargetFields.CUSTOMER_SECONDARY_PHONE)).isEqualTo("010-8765-4321");
    assertThat(normalized.hasError()).isFalse();
    assertThat(normalized.sourceId()).isEqualTo("123");
    assertThat(normalized.values().get(ImportTargetFields.CUSTOMER_PHONE))
        .isEqualTo("010-1234-5678");
    assertThat(normalized.values().get(ImportTargetFields.CUSTOMER_SECONDARY_PHONE))
        .isEqualTo("010-8765-4321");
    assertThat(data.sourceValues(parsed))
        .containsEntry("원본ID", "123")
        .containsEntry("이름", "홍길동")
        .containsEntry("연락처", "01012345678")
        .containsEntry("보조", "010-8765-4321");
  }

  private void assertProperty(ImportLoadedData data) {
    ParsedRow parsed = data.sheet().rows().get(0);

    Map<String, String> raw = data.rawByField(parsed);
    NormalizedRow normalized =
        normalizer.normalize(ImportTargetType.PROPERTY, raw, data.columnByField());

    assertThat(raw.get(ImportTargetFields.PROPERTY_SOURCE_ID)).isEqualTo("123");
    assertThat(raw.get(ImportTargetFields.MAINTENANCE_FEE_AMOUNT)).isEqualTo("12345");
    assertThat(raw.get(ImportTargetFields.EXCLUSIVE_AREA)).isEqualTo("84");
    assertThat(normalized.hasError()).isFalse();
    assertThat(normalized.sourceId()).isEqualTo("123");
    assertThat(normalized.values().get(ImportTargetFields.MAINTENANCE_FEE_AMOUNT))
        .isEqualTo(12345L);
    assertThat(data.sourceValues(parsed))
        .containsEntry("매물번호", "123")
        .containsEntry("매물명", "테스트 빌딩")
        .containsEntry("관리비", "12345")
        .containsEntry("전용면적", "84");
  }

  @Test
  void XLSX는_전화_열만_0_채움_값을_쓰고_원본_ID_열은_저장된_값을_쓴다() {
    byte[] content = xlsx(sheets("S", List.of(row("원본ID", "이름", "연락처", "보조"), customerRow())));

    assertCustomer(loaded(content, "a.xlsx", customerItems()));
  }

  @Test
  void XLS도_전화_열만_0_채움_값을_쓰고_원본_ID_열은_저장된_값을_쓴다() {
    byte[] content = xls(sheets("S", List.of(row("원본ID", "이름", "연락처", "보조"), customerRow())));

    assertCustomer(loaded(content, "a.xls", customerItems()));
  }

  @Test
  void XLSX는_0_채움_서식_관리비와_면적과_매물_원본_ID를_거부하지_않고_저장된_값으로_읽는다() {
    byte[] content = xlsx(sheets("S", List.of(row("매물번호", "매물명", "관리비", "전용면적"), propertyRow())));

    assertProperty(loaded(content, "a.xlsx", propertyItems()));
  }

  @Test
  void XLS도_0_채움_서식_관리비와_면적과_매물_원본_ID를_거부하지_않고_저장된_값으로_읽는다() {
    byte[] content = xls(sheets("S", List.of(row("매물번호", "매물명", "관리비", "전용면적"), propertyRow())));

    assertProperty(loaded(content, "a.xls", propertyItems()));
  }

  @Test
  void 전화_열이_아닌_열에_같은_서식의_숫자가_있어도_전화_열_매핑을_바꾸면_값이_따라_바뀐다() {
    byte[] content = xlsx(sheets("S", List.of(row("원본ID", "이름", "연락처", "보조"), customerRow())));
    ImportLoadedData asId =
        loaded(
            content,
            "a.xlsx",
            item("연락처", ImportTargetFields.CUSTOMER_SOURCE_ID),
            item("이름", ImportTargetFields.CUSTOMER_NAME));

    assertThat(asId.rawByField(asId.sheet().rows().get(0)))
        .containsEntry(ImportTargetFields.CUSTOMER_SOURCE_ID, "1012345678");
  }

  @Test
  void CSV는_모든_열이_텍스트_그대로다() {
    byte[] content =
        "원본ID,이름,연락처,보조\n0000123,홍길동,01012345678,010-8765-4321\n".getBytes(StandardCharsets.UTF_8);
    ImportLoadedData data = loaded(content, "a.csv", customerItems());
    ParsedRow parsed = data.sheet().rows().get(0);

    Map<String, String> raw = data.rawByField(parsed);

    assertThat(raw.get(ImportTargetFields.CUSTOMER_SOURCE_ID)).isEqualTo("0000123");
    assertThat(raw.get(ImportTargetFields.CUSTOMER_PHONE)).isEqualTo("01012345678");
    assertThat(raw.get(ImportTargetFields.CUSTOMER_SECONDARY_PHONE)).isEqualTo("010-8765-4321");
    assertThat(data.sourceValues(parsed)).containsEntry("원본ID", "0000123");
  }

  private static byte[] wideCustomerXlsx(String phoneHeader) {
    List<Object> header = row("열1", "열2", "열3", "열4", "열5", "열6", "열7", "열8", "이름", phoneHeader);
    Object[] values = new Object[10];
    for (int index = 0; index < 8; index++) {
      values[index] = new FormattedNumber(1012345678d, "00000000000");
    }
    values[8] = "홍길동";
    values[9] = new FormattedNumber(212345678d, "0000000000");
    return xlsx(sheets("S", List.of(header, row(values))));
  }

  @Test
  void 앞쪽에_채움_서식_열이_많아도_전화_헤더_열은_앞_0을_복원한다() {
    ImportLoadedData data =
        loaded(
            wideCustomerXlsx("연락처"),
            "a.xlsx",
            item("이름", ImportTargetFields.CUSTOMER_NAME),
            item("연락처", ImportTargetFields.CUSTOMER_PHONE));
    ParsedRow parsed = data.sheet().rows().get(0);

    NormalizedRow normalized =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            data.rawByField(parsed),
            data.columnByField(),
            null,
            data.phoneCells(parsed, Map.of()));

    assertThat(normalized.hasError()).isFalse();
    assertThat(normalized.values().get(ImportTargetFields.CUSTOMER_PHONE)).isEqualTo("0212345678");
  }

  @Test
  void 일반_이름_헤더의_9번째_이후_열을_전화로_매핑하면_행_오류로_막고_보정값이_있으면_통과한다() {
    ImportLoadedData data =
        loaded(
            wideCustomerXlsx("열10"),
            "a.xlsx",
            item("이름", ImportTargetFields.CUSTOMER_NAME),
            item("열10", ImportTargetFields.CUSTOMER_PHONE));
    ParsedRow parsed = data.sheet().rows().get(0);

    assertThat(data.phoneCells(parsed, Map.of()).lostPaddingFields())
        .containsExactly(ImportTargetFields.CUSTOMER_PHONE);
    NormalizedRow blocked =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            data.rawByField(parsed),
            data.columnByField(),
            null,
            data.phoneCells(parsed, Map.of()));

    assertThat(blocked.hasError()).isTrue();
    assertThat(blocked.warnings())
        .anyMatch(
            warning ->
                warning.code().equals("PHONE_PADDING_LOST")
                    && ImportTargetFields.CUSTOMER_PHONE.equals(warning.field())
                    && warning.message().contains("앞자리 0을 복원할 수 없습니다"));
    assertThat(blocked.values().get(ImportTargetFields.CUSTOMER_PHONE)).isNull();
    assertThat(blocked.errorSummary()).contains("PHONE_PADDING_LOST");

    Map<String, String> corrections = Map.of(ImportTargetFields.CUSTOMER_PHONE, "02-1234-5678");
    assertThat(data.phoneCells(parsed, corrections).lostPaddingFields()).isEmpty();
  }

  @Test
  void 전화로_매핑하지_않은_열이나_채움이_없었던_행은_오류가_아니다() {
    ImportLoadedData unmapped =
        loaded(
            wideCustomerXlsx("열10"),
            "a.xlsx",
            item("이름", ImportTargetFields.CUSTOMER_NAME),
            item("열1", ImportTargetFields.CUSTOMER_MEMO));
    ImportLoadedData plainRow =
        loaded(
            xlsx(
                sheets(
                    "S",
                    List.of(
                        row("열1", "열2", "열3", "열4", "열5", "열6", "열7", "열8", "열9"),
                        row(
                            new FormattedNumber(1012345678d, "00000000000"),
                            new FormattedNumber(1012345678d, "00000000000"),
                            new FormattedNumber(1012345678d, "00000000000"),
                            new FormattedNumber(1012345678d, "00000000000"),
                            new FormattedNumber(1012345678d, "00000000000"),
                            new FormattedNumber(1012345678d, "00000000000"),
                            new FormattedNumber(1012345678d, "00000000000"),
                            new FormattedNumber(1012345678d, "00000000000"),
                            "010-1234-5678")))),
            "a.xlsx",
            item("열9", ImportTargetFields.CUSTOMER_PHONE));

    assertThat(unmapped.phoneCells(unmapped.sheet().rows().get(0), Map.of()).lostPaddingFields())
        .isEmpty();
    assertThat(plainRow.phoneCells(plainRow.sheet().rows().get(0), Map.of()).lostPaddingFields())
        .isEmpty();
  }

  @Test
  void 전화_필드로_매핑된_민감_번호_숫자_셀은_채움_서식과_무관하게_거부한다() {
    for (double sensitive : new double[] {123456789012d, 9001011234567d, 1234567890123456d}) {
      for (String format : new String[] {"0".repeat(20), "0".repeat(18), "General"}) {
        byte[] content =
            xlsx(
                sheets(
                    "S",
                    List.of(row("이름", "연락처"), row("홍길동", new FormattedNumber(sensitive, format)))));
        ImportLoadedData data =
            loaded(
                content,
                "a.xlsx",
                item("이름", ImportTargetFields.CUSTOMER_NAME),
                item("연락처", ImportTargetFields.CUSTOMER_PHONE));
        ParsedRow parsed = data.sheet().rows().get(0);

        NormalizedRow normalized =
            normalizer.normalize(
                ImportTargetType.CUSTOMER,
                data.rawByField(parsed),
                data.columnByField(),
                null,
                data.phoneCells(parsed, Map.of()));

        assertThat(normalized.warnings())
            .as(format + " / " + sensitive)
            .anyMatch(warning -> warning.code().equals("SENSITIVE_DATA_DETECTED"));
      }
    }
  }

  @Test
  void 정상_전화번호_숫자_셀은_민감_번호로_오탐하지_않는다() {
    byte[] content =
        xlsx(
            sheets(
                "S",
                List.of(
                    row("이름", "연락처"),
                    row("홍길동", new FormattedNumber(1012345678d, "00000000000")))));
    ImportLoadedData data =
        loaded(
            content,
            "a.xlsx",
            item("이름", ImportTargetFields.CUSTOMER_NAME),
            item("연락처", ImportTargetFields.CUSTOMER_PHONE));
    ParsedRow parsed = data.sheet().rows().get(0);

    NormalizedRow normalized =
        normalizer.normalize(
            ImportTargetType.CUSTOMER,
            data.rawByField(parsed),
            data.columnByField(),
            null,
            data.phoneCells(parsed, Map.of()));

    assertThat(normalized.hasError()).isFalse();
  }

  private NormalizedRow phoneCell(double value, String format) {
    byte[] content =
        xlsx(
            sheets("S", List.of(row("이름", "연락처"), row("홍길동", new FormattedNumber(value, format)))));
    ImportLoadedData data =
        loaded(
            content,
            "a.xlsx",
            item("이름", ImportTargetFields.CUSTOMER_NAME),
            item("연락처", ImportTargetFields.CUSTOMER_PHONE));
    ParsedRow parsed = data.sheet().rows().get(0);
    return normalizer.normalize(
        ImportTargetType.CUSTOMER,
        data.rawByField(parsed),
        data.columnByField(),
        null,
        data.phoneCells(parsed, Map.of()));
  }

  private static boolean sensitive(NormalizedRow row) {
    return row.warnings().stream().anyMatch(w -> w.code().equals("SENSITIVE_DATA_DETECTED"));
  }

  @Test
  void 원본_10자리는_한국_휴대_인터넷전화_접두_11자리로_채워질_때만_일반_값_검사를_생략한다() {
    String eleven = "0".repeat(11);
    String dashed = "000-0000-0000";

    for (double allowed :
        new double[] {
          1012345678d, 1112345678d, 1612345678d, 1712345678d, 1812345678d, 1912345678d, 7012345678d
        }) {
      assertThat(sensitive(phoneCell(allowed, eleven))).as("" + allowed).isFalse();
      assertThat(phoneCell(allowed, eleven).hasError()).as("" + allowed).isFalse();
      assertThat(sensitive(phoneCell(allowed, dashed))).as("dashed " + allowed).isFalse();
    }
    for (double denied :
        new double[] {
          9912345678d, 9012345678d, 5012345678d, 3012345678d, 1212345678d, 2012345678d
        }) {
      assertThat(sensitive(phoneCell(denied, eleven))).as("" + denied).isTrue();
    }
    for (double denied : new double[] {123456789012d, 9001011234567d, 1234567890123456d}) {
      assertThat(sensitive(phoneCell(denied, eleven))).as("" + denied).isTrue();
      assertThat(sensitive(phoneCell(denied, "0".repeat(20)))).as("" + denied).isTrue();
    }
  }

  @Test
  void 채움값이_전화형이_아닌_서식은_원본_값으로_Y2와_같이_처리한다() {
    NormalizedRow short12 = phoneCell(15881234d, "0".repeat(12));
    assertThat(short12.hasError()).isFalse();
    assertThat(short12.values().get(ImportTargetFields.CUSTOMER_PHONE)).isEqualTo("15881234");

    NormalizedRow nine = phoneCell(15881234d, "0".repeat(9));
    assertThat(nine.hasError()).isFalse();
    assertThat(nine.values().get(ImportTargetFields.CUSTOMER_PHONE)).isEqualTo("015881234");
  }
}
