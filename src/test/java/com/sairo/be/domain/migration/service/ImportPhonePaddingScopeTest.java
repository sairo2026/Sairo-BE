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
}
