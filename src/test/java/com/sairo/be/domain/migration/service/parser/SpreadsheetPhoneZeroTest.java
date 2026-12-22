package com.sairo.be.domain.migration.service.parser;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.customer.service.SensitiveDataDetector;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class SpreadsheetPhoneZeroTest {

  private static byte[] workbook(Workbook workbook, String format) throws IOException {
    try (workbook) {
      Sheet sheet = workbook.createSheet("Sheet1");
      Row header = sheet.createRow(0);
      header.createCell(0).setCellValue("이름");
      header.createCell(1).setCellValue("연락처");
      Row row = sheet.createRow(1);
      row.createCell(0).setCellValue("홍길동");
      row.createCell(1).setCellValue(1012345678d);
      if (format != null) {
        CellStyle style = workbook.createCellStyle();
        style.setDataFormat(workbook.createDataFormat().getFormat(format));
        row.getCell(1).setCellStyle(style);
      }
      Row text = sheet.createRow(2);
      text.createCell(0).setCellValue("김철수");
      text.createCell(1).setCellValue("01012345678");
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      workbook.write(out);
      return out.toByteArray();
    }
  }

  private static String phone(byte[] content, String name, int row) {
    return SpreadsheetParser.parse(content, name, "Sheet1").sheets().get(0).rows().get(row).cell(1);
  }

  @Test
  void XLSX는_0으로_채우는_서식의_숫자_셀을_서식_자릿수대로_복원한다() throws IOException {
    assertThat(phone(workbook(new XSSFWorkbook(), "00000000000"), "a.xlsx", 0))
        .isEqualTo("01012345678");
    assertThat(phone(workbook(new XSSFWorkbook(), "000-0000-0000"), "a.xlsx", 0))
        .isEqualTo("010-1234-5678");
  }

  @Test
  void XLS도_0으로_채우는_서식의_숫자_셀을_서식_자릿수대로_복원한다() throws IOException {
    assertThat(phone(workbook(new HSSFWorkbook(), "00000000000"), "a.xls", 0))
        .isEqualTo("01012345678");
    assertThat(phone(workbook(new HSSFWorkbook(), "000-0000-0000"), "a.xls", 0))
        .isEqualTo("010-1234-5678");
  }

  @Test
  void 서식이_없거나_0으로_채우는_서식이_아닌_숫자_셀은_값을_그대로_둔다() throws IOException {
    for (String format : new String[] {null, "General", "#,##0", "0.00", "00000"}) {
      assertThat(phone(workbook(new XSSFWorkbook(), format), "a.xlsx", 0))
          .as("xlsx " + format)
          .isEqualTo("1012345678");
      assertThat(phone(workbook(new HSSFWorkbook(), format), "a.xls", 0))
          .as("xls " + format)
          .isEqualTo("1012345678");
    }
  }

  @Test
  void 문자_셀과_CSV는_앞_0을_그대로_보존한다() throws IOException {
    assertThat(phone(workbook(new XSSFWorkbook(), null), "a.xlsx", 1)).isEqualTo("01012345678");
    assertThat(phone(workbook(new HSSFWorkbook(), null), "a.xls", 1)).isEqualTo("01012345678");
    byte[] csv = "이름,연락처\n홍길동,010-1234-5678\n김철수,01012345678".getBytes(StandardCharsets.UTF_8);
    assertThat(phone(csv, "a.csv", 0)).isEqualTo("010-1234-5678");
    assertThat(phone(csv, "a.csv", 1)).isEqualTo("01012345678");
  }

  @Test
  void 전화번호_모양이_아닌_숫자는_0으로_채우는_서식이어도_복원하지_않아_민감정보_검사를_받는다() throws IOException {
    for (double value : new double[] {1234567890d, 7712345678d}) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      try (Workbook book = new XSSFWorkbook()) {
        Row row = book.createSheet("Sheet1").createRow(0);
        row.createCell(0).setCellValue("연락처");
        Row data = book.getSheet("Sheet1").createRow(1);
        data.createCell(0).setCellValue(value);
        CellStyle style = book.createCellStyle();
        style.setDataFormat(book.createDataFormat().getFormat("00000000000"));
        data.getCell(0).setCellStyle(style);
        book.write(out);
      }
      String cell =
          SpreadsheetParser.parse(out.toByteArray(), "a.xlsx", "Sheet1")
              .sheets()
              .get(0)
              .rows()
              .get(0)
              .cell(0);
      assertThat(cell).isEqualTo(CellValues.plain(value));
      assertThat(SensitiveDataDetector.detect(cell)).isTrue();
    }
  }

  @Test
  void 자릿수가_짧은_서식은_복원하지_않는다() {
    assertThat(CellValues.zeroPaddedFormat("0000")).isFalse();
    assertThat(CellValues.zeroPaddedFormat("000000000.00")).isFalse();
    assertThat(CellValues.zeroPaddedFormat("\"No\"0000000000")).isTrue();
    assertThat(CellValues.zeroPaddedFormat(null)).isFalse();
  }
}
