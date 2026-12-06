package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class ExportCsvCellTest {

  static Stream<String> formulaPrefixes() {
    return Stream.of(
        "=SUM(A1)",
        "+82-10-1234-5678",
        "-1+1",
        "@cmd",
        "\t=1",
        "\r=1",
        "\uFF1DSUM(A1)",
        "\uFF0B1",
        "\uFF0D1",
        "\uFF20cmd",
        " =1",
        "  +1",
        "\u00A0@x",
        "\n=1",
        "\u3000-1");
  }

  @ParameterizedTest
  @MethodSource("formulaPrefixes")
  void 수식으로_시작하는_문자열_셀은_작은따옴표를_앞에_붙인다(String text) {
    assertThat(ExportGenerationService.cell(text)).isEqualTo("'" + text);
  }

  @Test
  void 숫자와_불리언은_음수여도_값_그대로_둔다() {
    assertThat(ExportGenerationService.cell(-5L)).isEqualTo(-5L);
    assertThat(ExportGenerationService.cell(new BigDecimal("-12.50")))
        .isEqualTo(new BigDecimal("-12.50"));
    assertThat(ExportGenerationService.cell(Boolean.TRUE)).isEqualTo(Boolean.TRUE);
  }

  @Test
  void 일반_문자열과_null과_빈_문자열은_바꾸지_않는다() {
    assertThat(ExportGenerationService.cell("홍길동")).isEqualTo("홍길동");
    assertThat(ExportGenerationService.cell("a=b")).isEqualTo("a=b");
    assertThat(ExportGenerationService.cell("   ")).isEqualTo("   ");
    assertThat(ExportGenerationService.cell(" 홍길동 -1")).isEqualTo(" 홍길동 -1");
    assertThat(ExportGenerationService.cell("")).isEqualTo("");
    assertThat(ExportGenerationService.cell(null)).isNull();
    assertThat(ExportGenerationService.cell(LocalDate.of(2026, 1, 2))).isEqualTo("2026-01-02");
  }
}
