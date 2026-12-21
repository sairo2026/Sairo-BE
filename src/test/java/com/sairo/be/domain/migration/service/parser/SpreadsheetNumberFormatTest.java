package com.sairo.be.domain.migration.service.parser;

import static com.sairo.be.support.SpreadsheetFixtures.row;
import static com.sairo.be.support.SpreadsheetFixtures.sheets;
import static com.sairo.be.support.SpreadsheetFixtures.xls;
import static com.sairo.be.support.SpreadsheetFixtures.xlsx;
import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.SpreadsheetFixtures.FormattedNumber;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class SpreadsheetNumberFormatTest {

  private static String keepSheetOf(String fileName) {
    return fileName.endsWith(".csv") ? "Sheet1" : "S";
  }

  private static ParsedRow firstRow(byte[] content, String fileName) {
    ParsedSheet sheet =
        SpreadsheetParser.parse(content, fileName, keepSheetOf(fileName)).sheets().get(0);
    return sheet.rows().get(0);
  }

  private static List<String> read(byte[] content, String fileName) {
    return firstRow(content, fileName).cells();
  }

  private static List<String> readPhone(byte[] content, String fileName) {
    ParsedRow row = firstRow(content, fileName);
    return IntStream.range(0, row.cells().size()).mapToObj(row::phoneCell).toList();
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

  private static final List<String> PHONES_AS_STORED =
      List.of(
          "1012345678",
          "111234567",
          "212345678",
          "1012345678",
          "1012345678",
          "212345678",
          "212345678");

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
  void XLSX는_0_채움_서식의_숫자_셀을_저장된_값과_채운_값_둘_다_보존한다() {
    byte[] content = xlsx(sheets("S", List.of(row("연락처"), phones())));

    assertThat(read(content, "a.xlsx")).isEqualTo(PHONES_AS_STORED);
    assertThat(readPhone(content, "a.xlsx")).isEqualTo(EXPECTED_PHONES);
  }

  @Test
  void XLS도_0_채움_서식의_숫자_셀을_저장된_값과_채운_값_둘_다_보존한다() {
    byte[] content = xls(sheets("S", List.of(row("연락처"), phones())));

    assertThat(read(content, "a.xls")).isEqualTo(PHONES_AS_STORED);
    assertThat(readPhone(content, "a.xls")).isEqualTo(EXPECTED_PHONES);
  }

  @Test
  void 채움이_해당_없는_셀은_채운_값을_따로_갖지_않는다() {
    byte[] content = xlsx(sheets("S", List.of(row("값"), plainNumbers())));

    assertThat(firstRow(content, "a.xlsx").paddedCells()).isEmpty();
    assertThat(
            firstRow(xlsx(sheets("S", List.of(row("연락처"), phones()))), "a.xlsx")
                .paddedCells()
                .keySet())
        .containsExactlyInAnyOrder(0, 1, 2, 3, 4, 5, 6);
  }

  @Test
  void XLSX는_서식이_없거나_0_채움이_아닌_숫자는_저장된_값_그대로_읽는다() {
    byte[] content = xlsx(sheets("S", List.of(row("값"), plainNumbers())));

    assertThat(read(content, "a.xlsx")).isEqualTo(EXPECTED_PLAIN);
    assertThat(readPhone(content, "a.xlsx")).isEqualTo(EXPECTED_PLAIN);
  }

  @Test
  void XLS도_서식이_없거나_0_채움이_아닌_숫자는_저장된_값_그대로_읽는다() {
    byte[] content = xls(sheets("S", List.of(row("값"), plainNumbers())));

    assertThat(read(content, "a.xls")).isEqualTo(EXPECTED_PLAIN);
    assertThat(readPhone(content, "a.xls")).isEqualTo(EXPECTED_PLAIN);
  }

  @Test
  void 문자열_셀은_서식과_무관하게_그대로_읽는다() {
    List<Object> cells = row("01012345678", "010-1234-5678", "0212345678", "84.5", "'0123");
    List<String> expected = List.of("01012345678", "010-1234-5678", "0212345678", "84.5", "'0123");

    byte[] xlsxContent = xlsx(sheets("S", List.of(row("값"), cells)));
    byte[] xlsContent = xls(sheets("S", List.of(row("값"), cells)));

    assertThat(read(xlsxContent, "a.xlsx")).isEqualTo(expected);
    assertThat(read(xlsContent, "a.xls")).isEqualTo(expected);
    assertThat(readPhone(xlsxContent, "a.xlsx")).isEqualTo(expected);
    assertThat(readPhone(xlsContent, "a.xls")).isEqualTo(expected);
  }

  @Test
  void CSV는_0이_앞에_붙은_텍스트도_숫자_모양_텍스트도_변하지_않는다() {
    byte[] content =
        "A,B,C,D\n0000123,01012345678,1012345678,012-345\n".getBytes(StandardCharsets.UTF_8);

    ParsedRow row = firstRow(content, "a.csv");

    assertThat(row.cells()).containsExactly("0000123", "01012345678", "1012345678", "012-345");
    assertThat(row.paddedCells()).isEmpty();
    assertThat(readPhone(content, "a.csv"))
        .containsExactly("0000123", "01012345678", "1012345678", "012-345");
  }

  @Test
  void 수식_셀은_캐시된_값을_읽고_서식이_0_채움이면_채운_값도_보존한다() throws IOException {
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
            .containsExactly("2", "1012345678", "84.5");
        assertThat(readPhone(out.toByteArray(), "a." + extension))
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
  void 채움_변환은_정수이고_자릿수가_모자랄_때만_값을_돌려준다() {
    assertThat(CellValues.zeroPadded(1012345678d, "00000000000")).isEqualTo("01012345678");
    assertThat(CellValues.zeroPadded(1012345678d, "0000000000")).isNull();
    assertThat(CellValues.zeroPadded(1012345678d, "000000000")).isNull();
    assertThat(CellValues.zeroPadded(5.5, "0000")).isNull();
    assertThat(CellValues.zeroPadded(5, null)).isNull();
    assertThat(CellValues.zeroPadded(5, "0000;0000")).isNull();
    assertThat(CellValues.zeroPadded(5, "0000\"원\"")).isNull();
    assertThat(CellValues.zeroPadded(5, "0000\"-")).isNull();
    assertThat(CellValues.zeroPadded(12345, "000-000")).isEqualTo("012-345");
  }

  @Test
  void 채운_결과가_24자를_넘는_서식은_채움_없이_저장된_값으로_읽는다() {
    String twentyFour = "0".repeat(24);
    String twentyFive = "0".repeat(25);

    assertThat(CellValues.zeroPadded(12345, twentyFour)).isEqualTo("0".repeat(19) + "12345");
    assertThat(CellValues.zeroPadded(12345, twentyFive)).isNull();
    assertThat(CellValues.zeroPadded(12345, "0".repeat(20) + "-0000")).isNull();

    byte[] content =
        xlsx(sheets("S", List.of(row("값"), row(new FormattedNumber(12345, twentyFive)))));
    ParsedRow parsed = firstRow(content, "a.xlsx");
    assertThat(parsed.cells()).containsExactly("12345");
    assertThat(parsed.paddedCells()).isEmpty();
    assertThat(
            readPhone(
                xls(sheets("S", List.of(row("값"), row(new FormattedNumber(12345, twentyFive))))),
                "a.xls"))
        .containsExactly("12345");
  }

  @Test
  void 채움_셀이_많아도_보유_문자_수_상한_검사는_일반_문자열_기준이라_Y2와_같다() {
    SheetAccumulator accumulator = new SheetAccumulator("S", true);
    int columns = 95;
    accumulator.addRow(1, Collections.nCopies(columns, "열"));
    Map<Integer, String> padded = new HashMap<>();
    for (int column = 0; column < columns; column++) {
      padded.put(column, "0".repeat(15) + "12345");
    }
    for (int rowNumber = 2; rowNumber <= 9_001; rowNumber++) {
      accumulator.addRow(rowNumber, Collections.nCopies(columns, "12345"), padded);
    }

    ParsedSheet sheet = accumulator.finish();

    assertThat(sheet.rows()).hasSize(9_000);
    assertThat(sheet.rows().get(8_999).phoneCell(94)).isEqualTo("00000000000000012345");
    assertThat(sheet.rows().get(8_999).cell(94)).isEqualTo("12345");
  }
}
