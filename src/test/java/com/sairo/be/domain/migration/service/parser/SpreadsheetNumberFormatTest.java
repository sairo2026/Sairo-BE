package com.sairo.be.domain.migration.service.parser;

import static com.sairo.be.support.SpreadsheetFixtures.row;
import static com.sairo.be.support.SpreadsheetFixtures.sheets;
import static com.sairo.be.support.SpreadsheetFixtures.xls;
import static com.sairo.be.support.SpreadsheetFixtures.xlsx;
import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.SpreadsheetFixtures.FormattedNumber;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class SpreadsheetNumberFormatTest {

  private static List<String> read(byte[] content, String fileName) {
    ParsedSheet sheet = SpreadsheetParser.parse(content, fileName, "S").sheets().get(0);
    return sheet.rows().get(0).cells();
  }

  private static List<Object> phones() {
    return row(
        new FormattedNumber(1012345678d, "00000000000"),
        new FormattedNumber(111234567d, "0000000000"),
        new FormattedNumber(212345678d, "0000000000"),
        new FormattedNumber(1012345678d, "000-0000-0000"),
        new FormattedNumber(1012345678d, "000\\-0000\\-0000"),
        new FormattedNumber(212345678d, "00\"-\"0000\"-\"0000"),
        new FormattedNumber(212345678d, "(00) 0000-0000"));
  }

  private static final List<String> EXPECTED_PHONES =
      List.of(
          "01012345678",
          "0111234567",
          "0212345678",
          "010-1234-5678",
          "010-1234-5678",
          "02-1234-5678",
          "(02) 1234-5678");

  private static List<Object> plainNumbers() {
    return row(
        84.5,
        150000000,
        1012345678d,
        new FormattedNumber(84.5, "0.0"),
        new FormattedNumber(150000000, "#,##0"),
        new FormattedNumber(150000000, "0\"원\""),
        new FormattedNumber(84, "0\"평\""),
        new FormattedNumber(1012345678d, "General"),
        new FormattedNumber(1012345678d, "0"),
        new FormattedNumber(0.25, "0%"),
        new FormattedNumber(12345, "00000"),
        new FormattedNumber(5.5, "0000"),
        new FormattedNumber(-5, "0000"));
  }

  private static final List<String> EXPECTED_PLAIN =
      List.of(
          "84.5",
          "150000000",
          "1012345678",
          "84.5",
          "150000000",
          "150000000",
          "84",
          "1012345678",
          "1012345678",
          "0.25",
          "12345",
          "5.5",
          "-5");

  @Test
  void XLSX는_0_채움_서식의_전화번호_숫자_셀을_표시_문자열대로_읽는다() {
    byte[] content = xlsx(sheets("S", List.of(row("연락처"), phones())));

    assertThat(read(content, "a.xlsx")).isEqualTo(EXPECTED_PHONES);
  }

  @Test
  void XLS도_0_채움_서식의_전화번호_숫자_셀을_표시_문자열대로_읽는다() {
    byte[] content = xls(sheets("S", List.of(row("연락처"), phones())));

    assertThat(read(content, "a.xls")).isEqualTo(EXPECTED_PHONES);
  }

  @Test
  void XLSX는_서식이_없거나_0_채움이_아닌_숫자는_저장된_값_그대로_읽는다() {
    byte[] content = xlsx(sheets("S", List.of(row("값"), plainNumbers())));

    assertThat(read(content, "a.xlsx")).isEqualTo(EXPECTED_PLAIN);
  }

  @Test
  void XLS도_서식이_없거나_0_채움이_아닌_숫자는_저장된_값_그대로_읽는다() {
    byte[] content = xls(sheets("S", List.of(row("값"), plainNumbers())));

    assertThat(read(content, "a.xls")).isEqualTo(EXPECTED_PLAIN);
  }

  @Test
  void 문자열_셀은_서식과_무관하게_그대로_읽는다() {
    List<Object> cells = row("01012345678", "010-1234-5678", "0212345678", "84.5", "'0123");
    List<String> expected = List.of("01012345678", "010-1234-5678", "0212345678", "84.5", "'0123");

    assertThat(read(xlsx(sheets("S", List.of(row("값"), cells))), "a.xlsx")).isEqualTo(expected);
    assertThat(read(xls(sheets("S", List.of(row("값"), cells))), "a.xls")).isEqualTo(expected);
  }

  @Test
  void 수식_셀은_캐시된_값을_읽고_서식이_0_채움이면_표시대로_채운다() throws IOException {
    for (String extension : List.of("xlsx", "xls")) {
      try (Workbook workbook = extension.equals("xlsx") ? new XSSFWorkbook() : new HSSFWorkbook()) {
        Sheet sheet = workbook.createSheet("S");
        sheet.createRow(0).createCell(0).setCellValue("값");
        Row row = sheet.createRow(1);
        row.createCell(0).setCellFormula("1+1");
        row.createCell(1).setCellFormula("1000000000+12345678");
        CellStyle padded = workbook.createCellStyle();
        padded.setDataFormat(
            workbook.getCreationHelper().createDataFormat().getFormat("00000000000"));
        row.getCell(1).setCellStyle(padded);
        row.createCell(2).setCellFormula("84.5");
        workbook.getCreationHelper().createFormulaEvaluator().evaluateAll();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        workbook.write(out);

        assertThat(read(out.toByteArray(), "a." + extension))
            .containsExactly("2", "01012345678", "84.5");
      }
    }
  }

  @Test
  void 서식이_일반인_숫자_셀은_자동으로_보정하지_않는다() {
    byte[] content = xlsx(sheets("S", List.of(row("연락처"), row(1012345678d, 111234567d))));

    assertThat(read(content, "a.xlsx")).containsExactly("1012345678", "111234567");
  }

  @Test
  void 숫자_셀_변환은_정수와_전각_자릿수가_모자랄_때만_채운다() {
    assertThat(CellValues.number(1012345678d, "00000000000")).isEqualTo("01012345678");
    assertThat(CellValues.number(1012345678d, "0000000000")).isEqualTo("1012345678");
    assertThat(CellValues.number(1012345678d, "000000000")).isEqualTo("1012345678");
    assertThat(CellValues.number(5.5, "0000")).isEqualTo("5.5");
    assertThat(CellValues.number(5, null)).isEqualTo("5");
    assertThat(CellValues.number(5, "0000;0000")).isEqualTo("5");
    assertThat(CellValues.number(5, "0000\"원\"")).isEqualTo("5");
    assertThat(CellValues.number(5, "0000\"-")).isEqualTo("5");
  }
}
