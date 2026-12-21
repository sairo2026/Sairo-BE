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
        new FormattedNumber(212345678d, "00\"-\"0000\"-\"0000"));
  }

  private static final List<String> PHONES_AS_STORED =
      List.of("1012345678", "111234567", "212345678", "1012345678", "1012345678", "212345678");

  private static final List<String> EXPECTED_PHONES =
      List.of(
          "01012345678",
          "0111234567",
          "0212345678",
          "010-1234-5678",
          "010-1234-5678",
          "02-1234-5678");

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
  void 괄호가_있는_서식도_채운_값을_보존한다() {
    byte[] content =
        xlsx(
            sheets(
                "S", List.of(row("연락처"), row(new FormattedNumber(212345678d, "(00) 0000-0000")))));

    assertThat(readPhone(content, "a.xlsx")).containsExactly("(02) 1234-5678");
    assertThat(read(content, "a.xlsx")).containsExactly("212345678");
  }

  @Test
  void 채움이_해당_없는_셀은_채운_값을_따로_갖지_않는다() {
    byte[] content = xlsx(sheets("S", List.of(row("값"), plainNumbers())));

    assertThat(firstRow(content, "a.xlsx").paddedCells()).isEmpty();
    assertThat(
            firstRow(xlsx(sheets("S", List.of(row("연락처"), phones()))), "a.xlsx")
                .paddedCells()
                .keySet())
        .containsExactlyInAnyOrder(0, 1, 2, 3, 4, 5);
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
    assertThat(sheet.rows().get(8_999).phoneCell(5)).isEqualTo("00000000000000012345");
    assertThat(sheet.rows().get(8_999).phoneCell(94)).isEqualTo("12345");
    assertThat(sheet.rows().get(8_999).cell(94)).isEqualTo("12345");
  }

  @Test
  void 시트당_채움을_보관하는_열은_처음_채움이_생긴_순서로_6개까지다() {
    SheetAccumulator accumulator = new SheetAccumulator("S", true);
    accumulator.addRow(1, Collections.nCopies(10, "열"));
    Map<Integer, String> first = new HashMap<>();
    for (int column = 2; column < 10; column++) {
      first.put(column, "0" + column);
    }
    accumulator.addRow(2, Collections.nCopies(10, "1"), first);
    Map<Integer, String> second = new HashMap<>();
    second.put(0, "00");
    second.put(9, "09");
    second.put(7, "07");
    accumulator.addRow(3, Collections.nCopies(10, "1"), second);

    ParsedSheet sheet = accumulator.finish();
    ParsedRow row = sheet.rows().get(0);

    assertThat(row.paddedCells().keySet()).containsExactlyInAnyOrder(2, 3, 4, 5, 6, 7);
    assertThat(row.phoneCell(7)).isEqualTo("07");
    assertThat(row.phoneCell(8)).isEqualTo("1");
    assertThat(row.phoneCell(9)).isEqualTo("1");
    ParsedRow next = sheet.rows().get(1);
    assertThat(next.paddedCells().keySet()).containsExactly(7);
    assertThat(next.phoneCell(0)).isEqualTo("1");
    assertThat(next.phoneCell(9)).isEqualTo("1");
  }

  @Test
  void XLSX와_XLS도_채움_열이_7개_이상이면_앞_6열만_채움을_보관한다() {
    List<Object> cells =
        row(
            new FormattedNumber(1012345678d, "00000000000"),
            new FormattedNumber(1012345678d, "00000000000"),
            new FormattedNumber(1012345678d, "00000000000"),
            new FormattedNumber(1012345678d, "00000000000"),
            new FormattedNumber(1012345678d, "00000000000"),
            new FormattedNumber(1012345678d, "00000000000"),
            new FormattedNumber(1012345678d, "00000000000"),
            new FormattedNumber(1012345678d, "00000000000"));
    List<String> expected =
        List.of(
            "01012345678",
            "01012345678",
            "01012345678",
            "01012345678",
            "01012345678",
            "01012345678",
            "1012345678",
            "1012345678");

    byte[] xlsxContent = xlsx(sheets("S", List.of(row("값"), cells)));
    byte[] xlsContent = xls(sheets("S", List.of(row("값"), cells)));

    assertThat(readPhone(xlsxContent, "a.xlsx")).isEqualTo(expected);
    assertThat(readPhone(xlsContent, "a.xls")).isEqualTo(expected);
    assertThat(read(xlsxContent, "a.xlsx")).doesNotContain("01012345678");
  }

  @Test
  void 채움_서식_열이_앞에_8개_있어도_전화_헤더_열은_앞_0을_복원한다() {
    List<Object> header = row("열1", "열2", "열3", "열4", "열5", "열6", "열7", "열8", "연락처");
    Object[] values = new Object[9];
    for (int index = 0; index < 9; index++) {
      values[index] = new FormattedNumber(1012345678d, "00000000000");
    }
    List<Object> data = row(values);

    byte[] xlsxContent = xlsx(sheets("S", List.of(header, data)));
    byte[] xlsContent = xls(sheets("S", List.of(header, data)));

    for (List<String> phone :
        List.of(readPhone(xlsxContent, "a.xlsx"), readPhone(xlsContent, "a.xls"))) {
      assertThat(phone.subList(0, 6)).containsOnly("01012345678");
      assertThat(phone.subList(6, 8)).containsOnly("1012345678");
      assertThat(phone.get(8)).isEqualTo("01012345678");
    }
  }

  @Test
  void 헤더가_전화_관련_영문이어도_대소문자와_상관없이_전화_후보_열이다() {
    SheetAccumulator accumulator = new SheetAccumulator("S", true);
    List<String> header = new java.util.ArrayList<>(Collections.nCopies(8, "열"));
    header.addAll(List.of("Mobile", "TEL", "휴대폰", "핸드폰", "Phone No", "Cell", "모바일", "전화"));
    accumulator.addRow(1, header);
    Map<Integer, String> padded = new HashMap<>();
    for (int column = 0; column < header.size(); column++) {
      padded.put(column, "0" + column);
    }
    accumulator.addRow(2, Collections.nCopies(header.size(), "1"), padded);

    ParsedRow row = accumulator.finish().rows().get(0);

    assertThat(row.paddedCells().keySet())
        .containsExactlyInAnyOrder(0, 1, 2, 3, 4, 5, 8, 9, 10, 11, 12, 13);
    assertThat(row.paddingLost(6)).isTrue();
    assertThat(row.paddingLost(7)).isTrue();
    assertThat(row.paddingLost(14)).isTrue();
    assertThat(row.paddingLost(15)).isTrue();
    assertThat(row.paddingLost(8)).isFalse();
  }

  @Test
  void 헤더가_모두_전화여도_채움_보관은_6열이고_섞여_있어도_총_12열이다() {
    int columns = SpreadsheetParser.MAX_COLUMNS;
    List<String> allPhone = Collections.nCopies(columns, "전화");
    List<String> mixed = new java.util.ArrayList<>();
    for (int column = 0; column < columns; column++) {
      mixed.add(column % 2 == 0 ? "전화" : "열");
    }
    Map<Integer, String> padded = new HashMap<>();
    for (int column = 0; column < columns; column++) {
      padded.put(column, "0".repeat(19) + "5");
    }
    for (List<String> header : List.of(allPhone, mixed)) {
      SheetAccumulator accumulator = new SheetAccumulator("S", true);
      accumulator.addRow(1, header);
      for (int rowNumber = 2; rowNumber <= SpreadsheetParser.MAX_ROWS + 1; rowNumber++) {
        accumulator.addRow(rowNumber, Collections.nCopies(columns, "5"), padded);
      }

      ParsedSheet sheet = accumulator.finish();

      long retained = sheet.rows().stream().mapToLong(row -> row.paddedCells().size()).sum();
      long expected = header == allPhone ? 6L : 12L;
      assertThat(retained).isEqualTo(expected * SpreadsheetParser.MAX_ROWS);
      assertThat(sheet.rows().get(0).paddingLost(columns - 1)).isTrue();
    }
  }

  @Test
  void 만_행_백_열_전_셀이_채움_서식이어도_보관_항목은_6만_개_이하다() {
    SheetAccumulator accumulator = new SheetAccumulator("S", true);
    int columns = SpreadsheetParser.MAX_COLUMNS;
    accumulator.addRow(1, Collections.nCopies(columns, "열"));
    Map<Integer, String> padded = new HashMap<>();
    for (int column = 0; column < columns; column++) {
      padded.put(column, "0".repeat(19) + "5");
    }
    for (int rowNumber = 2; rowNumber <= SpreadsheetParser.MAX_ROWS + 1; rowNumber++) {
      accumulator.addRow(rowNumber, Collections.nCopies(columns, "5"), padded);
    }

    ParsedSheet sheet = accumulator.finish();

    long retained = sheet.rows().stream().mapToLong(row -> row.paddedCells().size()).sum();
    assertThat(sheet.rows()).hasSize(SpreadsheetParser.MAX_ROWS);
    assertThat(retained)
        .isEqualTo((long) SpreadsheetParser.MAX_PADDED_COLUMNS * SpreadsheetParser.MAX_ROWS)
        .isLessThanOrEqualTo(60_000L);
  }

  @Test
  void 서식_문자열이_64자를_넘으면_바로_채움_없음으로_돌려준다() {
    String longFormat = "0".repeat(10) + " ".repeat(60);

    assertThat(CellValues.zeroPadded(5, longFormat)).isNull();
    assertThat(CellValues.zeroPadded(5, "0".repeat(64))).isNull();
    assertThat(CellValues.zeroPadded(5, "0".repeat(11))).isEqualTo("00000000005");
    assertThat(new CellValues.PaddingFormats().zeroPadded(5, longFormat)).isNull();
  }

  @Test
  void 서식_템플릿_캐시를_써도_결과가_같고_캐시가_가득_차도_계속_맞게_읽는다() {
    CellValues.PaddingFormats formats = new CellValues.PaddingFormats();
    List<String> samples = new java.util.ArrayList<>();
    for (int width = 1; width <= 24; width++) {
      samples.add("0".repeat(width));
      samples.add("0".repeat(width) + "-0");
      samples.add("(" + "0".repeat(width) + ")");
    }
    samples.addAll(List.of("0.0", "#,##0", "0\"원\"", "General", "0000;0000", "0".repeat(25)));
    for (int round = 0; round < 3; round++) {
      for (String format : samples) {
        for (double value : new double[] {0, 5, 12345, 1012345678d, 5.5, -3}) {
          assertThat(formats.zeroPadded(value, format))
              .as(format + " / " + value)
              .isEqualTo(CellValues.phoneForm(CellValues.zeroPadded(value, format)));
        }
      }
    }
    assertThat(formats.zeroPadded(5, null)).isNull();
  }

  @Test
  void 채움값이_전화형이_아니면_채움_없이_저장된_값으로_읽는다() {
    assertThat(CellValues.phoneForm("01012345678")).isEqualTo("01012345678");
    assertThat(CellValues.phoneForm("010-1234-5678")).isEqualTo("010-1234-5678");
    assertThat(CellValues.phoneForm("(02) 1234-5678")).isEqualTo("(02) 1234-5678");
    assertThat(CellValues.phoneForm("015881234")).isEqualTo("015881234");
    assertThat(CellValues.phoneForm("000015881234")).isNull();
    assertThat(CellValues.phoneForm("00000000123456789012")).isNull();
    assertThat(CellValues.phoneForm("01234567")).isNull();
    assertThat(CellValues.phoneForm(null)).isNull();

    byte[] twelve =
        xlsx(sheets("S", List.of(row("값"), row(new FormattedNumber(15881234d, "0".repeat(12))))));
    ParsedRow row = firstRow(twelve, "a.xlsx");
    assertThat(row.cells()).containsExactly("15881234");
    assertThat(row.paddedCells()).isEmpty();
    assertThat(readPhone(twelve, "a.xlsx")).containsExactly("15881234");

    byte[] nine =
        xls(sheets("S", List.of(row("값"), row(new FormattedNumber(15881234d, "0".repeat(9))))));
    assertThat(readPhone(nine, "a.xls")).containsExactly("015881234");
    assertThat(read(nine, "a.xls")).containsExactly("15881234");
  }
}
