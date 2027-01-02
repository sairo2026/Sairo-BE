package com.sairo.be.domain.migration.service;

import static com.sairo.be.domain.migration.ImportWorkbookFixture.filled;
import static com.sairo.be.domain.migration.ImportWorkbookFixture.template;
import static com.sairo.be.domain.migration.entity.ImportTargetType.CUSTOMER;
import static com.sairo.be.domain.migration.entity.ImportTargetType.PROPERTY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.migration.entity.ImportMappingItem;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ImportWorkbookTest {
  private final ImportRecordBodyBuilder bodies = new ImportRecordBodyBuilder(null);

  private NormalizedRow read(byte[] file, ImportTargetType type, String name, int columns) {
    var parsed = SpreadsheetParser.parse(file, "input.xlsx", name);
    assertThat(ImportUploadService.initialSheet(parsed, type)).isEqualTo(name);
    var sheet = parsed.find(name).orElseThrow();
    var suggestions =
        ImportSuggestionRefiner.refine(
            new RuleBasedHeaderMappingSuggester()
                .suggest(ImportTargetFields.forType(type), sheet.headers()),
            sheet);
    assertThat(suggestions).hasSize(columns);
    var items =
        suggestions.stream()
            .map(s -> ImportMappingItem.of(1L, s.sourceColumn(), s.targetField(), null))
            .toList();
    var loaded = new ImportLoadedData(null, null, items, sheet);
    var row = sheet.rows().getFirst();
    assertThat(loaded.previewFields().apply(row)).isEqualTo(loaded.rawByField(row));
    return new ImportRowNormalizer()
        .normalize(type, loaded.rawByField(row), loaded.columnByField());
  }

  @Test
  void 간편_양식은_법인여부만_제외하고_공개_표준_양식과_같다() throws Exception {
    byte[] file = template("simple");
    assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(file)))
        .isEqualTo("36948fa92bf060395868db7b22c999acffd67fbb3fe6a9c1cc3ea330b75d781f");
    var simple = SpreadsheetParser.parse(file, "input.xlsx", null);
    var standard = SpreadsheetParser.parse(template("standard"), "input.xlsx", null);
    assertThat(simple.find("고객").orElseThrow().headers())
        .containsExactlyElementsOf(
            standard.find("고객").orElseThrow().headers().stream()
                .filter(h -> !h.equals("법인여부"))
                .toList());
    assertThat(simple.find("매물")).isEqualTo(standard.find("매물"));
    assertThatThrownBy(() -> ImportUploadService.initialSheet(simple, PROPERTY))
        .isInstanceOf(BusinessException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"simple", "standard"})
  void 매물만_입력한_양식의_빈_고객_시트를_대신_읽지_않고_관리비_0을_보존한다(String variant) throws Exception {
    var file =
        filled(
            variant,
            List.of(),
            List.of(List.of("0007", "합성매물", "", "", 32.5, "", "", "", "", "", "아니오", 0)));
    var row = read(file, PROPERTY, "매물", 16);
    assertThat(row.hasError()).isFalse();
    assertThat(row.sourceId()).isEqualTo("0007");
    var body = bodies.property(row.values(), null);
    assertThat(body.get("maintenanceFeeAmount").asLong()).isZero();
    assertThat(body.get("exclusiveAreaSqm").asDouble()).isEqualTo(32.5);
    var parsed = SpreadsheetParser.parse(file, "input.xlsx", null);
    assertThatThrownBy(() -> ImportUploadService.initialSheet(parsed, CUSTOMER))
        .isInstanceOf(BusinessException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"예", "아니오", " ", "미제공"})
  void 고객만_입력한_두_양식에서_법인여부와_앞자리_0을_신규_저장_요청까지_보존한다(String flag) throws Exception {
    boolean simple = flag.equals("미제공");
    List<Object> cells =
        simple
            ? List.of("0009", "합성고객", "01000000000", "0000000", "", "합성메모")
            : List.of("0009", "합성고객", flag, "01000000000", "0000000", "", "합성메모");
    var file = filled(simple ? "simple" : "standard", List.of(cells), List.of());
    var row = read(file, CUSTOMER, "고객", cells.size());
    assertThat(row.hasError()).isFalse();
    assertThat(row.sourceId()).isEqualTo("0009");
    if (simple)
      assertThat(row.values()).doesNotContainKey(ImportTargetFields.CUSTOMER_IS_CORPORATION);
    if (flag.isBlank())
      assertThat(row.values()).containsEntry(ImportTargetFields.CUSTOMER_IS_CORPORATION, null);
    var principal = new StaffPrincipal(1L, 1L, 1L, "합성", StaffRole.OWNER);
    var body = bodies.customer(principal, row.values(), LocalDate.of(2030, 1, 1));
    assertThat(body.get("isCorporation").asBoolean()).isEqualTo(flag.equals("예"));
    assertThat(body.get("phone").asString()).isEqualTo("010-0000-0000");
    assertThat(body.get("secondaryPhone").asString()).isEqualTo("0000000");
    assertThat(body.get("memo").asString()).isEqualTo("합성메모");
  }

  @ParameterizedTest
  @ValueSource(strings = {"simple", "standard"})
  void 고객명과_매물명은_필수다(String variant) throws Exception {
    var file = filled(variant, List.of(List.of(0, " ")), List.of(List.of("0001", " ")));
    var customer = read(file, CUSTOMER, "고객", variant.equals("simple") ? 6 : 7);
    assertThat(customer.sourceId()).isEqualTo("0");
    assertThat(customer.errorSummary()).contains("REQUIRED_VALUE_MISSING(customerName)");
    assertThat(read(file, PROPERTY, "매물", 16).errorSummary())
        .contains("REQUIRED_VALUE_MISSING(propertyName)");
  }
}
