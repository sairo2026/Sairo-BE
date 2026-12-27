package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class ImportCsvCellTest {

  static Stream<String> formulaPrefixes() {
    return Stream.of(
        "=SUM(A1)",
        "+82-10-1234-5678",
        "-1+1",
        "@cmd",
        "\t=1",
        "\r=1",
        "＝SUM(A1)",
        "＋1",
        "－1",
        "＠cmd",
        " =1",
        "  +1",
        " @x",
        "　-1");
  }

  @ParameterizedTest
  @MethodSource("formulaPrefixes")
  void 수식으로_시작하는_값은_작은따옴표를_앞에_붙인다(String text) {
    assertThat(ImportRowResultService.csvCell(text)).startsWith(startsWithQuote(text));
  }

  private static String startsWithQuote(String text) {
    boolean quoted =
        text.contains(",")
            || text.contains("\"")
            || text.contains("\n")
            || text.contains("\r")
            || text.contains("\t")
            || text.contains(";");
    return quoted ? "\"'" : "'";
  }

  @Test
  void 헤더에_다른_구분자가_많아도_재업로드하면_원본_열이_유지된다() {
    for (String header : new String[] {"코드;부서;등급;설명", "코드\t부서\t등급\t설명"}) {
      String csv = "성명,이메일," + ImportRowResultService.csvCell(header) + "\r\n가,나,다\r\n";
      var sheet =
          SpreadsheetParser.parse(csv.getBytes(StandardCharsets.UTF_8), "retry.csv", "Sheet1")
              .sheets()
              .getFirst();
      assertThat(sheet.headers()).hasSize(3);
      assertThat(sheet.rows().getFirst().cell(2)).isEqualTo("다");
    }
  }

  @Test
  void 실패_행_파일_수식_보호와_원본_작은따옴표가_여러_번_왕복해도_보존된다() {
    for (int quotes = 0; quotes <= 4; quotes++) {
      String original = "'".repeat(quotes) + "=보류,\"확인\"";
      String value = original;
      for (int cycle = 0; cycle < 3; cycle++) {
        String file = "메모\r\n" + ImportRowResultService.csvCell(value) + "\r\n";
        value =
            SpreadsheetParser.parse(file.getBytes(StandardCharsets.UTF_8), "retry.csv", "Sheet1")
                .sheets()
                .getFirst()
                .rows()
                .getFirst()
                .cell(0);
        assertThat(value).isEqualTo(original);
      }
    }
  }

  @Test
  void 부호가_붙은_순수_숫자와_일반_문자열은_바꾸지_않는다() {
    assertThat(ImportRowResultService.csvCell("-5")).isEqualTo("-5");
    assertThat(ImportRowResultService.csvCell("+12.50")).isEqualTo("+12.50");
    assertThat(ImportRowResultService.csvCell("홍길동")).isEqualTo("홍길동");
    assertThat(ImportRowResultService.csvCell("a=b")).isEqualTo("a=b");
    assertThat(ImportRowResultService.csvCell(null)).isEmpty();
  }

  @Test
  void 쉼표와_따옴표가_있으면_큰따옴표로_감싼다() {
    assertThat(ImportRowResultService.csvCell("a,\"b\"")).isEqualTo("\"a,\"\"b\"\"\"");
  }
}
