package com.sairo.be.domain.migration.service.parser;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.time.LocalDate;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class SpreadsheetNumberFidelityTest {

  private static byte[] bytes(Workbook workbook) throws Exception {
    try (workbook;
        ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      workbook.write(out);
      return out.toByteArray();
    }
  }

  private static void fill(Workbook workbook, boolean withDate) {
    Sheet sheet = workbook.createSheet("Sheet1");
    Row header = sheet.createRow(0);
    header.createCell(0).setCellValue("번호");
    header.createCell(1).setCellValue("전화");
    header.createCell(2).setCellValue("금액");
    header.createCell(3).setCellValue("날짜");
    Row row = sheet.createRow(1);
    CellStyle padded = workbook.createCellStyle();
    padded.setDataFormat(workbook.createDataFormat().getFormat("000"));
    Cell number = row.createCell(0);
    number.setCellValue(7);
    number.setCellStyle(padded);
    CellStyle phone = workbook.createCellStyle();
    phone.setDataFormat(workbook.createDataFormat().getFormat("00000000000"));
    Cell tel = row.createCell(1);
    tel.setCellValue(1012345678d);
    tel.setCellStyle(phone);
    CellStyle grouped = workbook.createCellStyle();
    grouped.setDataFormat(workbook.createDataFormat().getFormat("#,##0"));
    Cell money = row.createCell(2);
    money.setCellValue(1500000);
    money.setCellStyle(grouped);
    if (withDate) {
      CellStyle date = workbook.createCellStyle();
      date.setDataFormat(workbook.createDataFormat().getFormat("yyyy-mm-dd"));
      Cell day = row.createCell(3);
      day.setCellValue(
          org.apache.poi.ss.usermodel.DateUtil.getExcelDate(
              LocalDate.of(2026, 1, 5).atStartOfDay(), true));
      day.setCellStyle(date);
    }
  }

  private static java.util.List<String> firstRow(byte[] content, String name) {
    return SpreadsheetParser.parse(content, name, "Sheet1").sheets().get(0).rows().get(0).cells();
  }

  @Test
  void XLSX의_열한_자리_0_채움_서식은_앞자리_0을_살리고_짧은_서식과_천단위_서식은_숫자만_남긴다() throws Exception {
    XSSFWorkbook workbook = new XSSFWorkbook();
    fill(workbook, false);

    var cells = firstRow(bytes(workbook), "a.xlsx");

    assertThat(cells.get(0)).isEqualTo("7");
    assertThat(cells.get(1)).isEqualTo("01012345678");
    assertThat(cells.get(2)).isEqualTo("1500000");
  }

  @Test
  void XLS의_열한_자리_0_채움_서식도_앞자리_0을_살리고_짧은_서식은_그대로_둔다() throws Exception {
    HSSFWorkbook workbook = new HSSFWorkbook();
    fill(workbook, false);

    var cells = firstRow(bytes(workbook), "a.xls");

    assertThat(cells.get(0)).isEqualTo("7");
    assertThat(cells.get(1)).isEqualTo("01012345678");
    assertThat(cells.get(2)).isEqualTo("1500000");
  }

  @Test
  void XLSX의_1904_날짜_체계는_같은_날짜로_읽는다() throws Exception {
    XSSFWorkbook workbook = new XSSFWorkbook();
    workbook.getCTWorkbook().addNewWorkbookPr().setDate1904(true);
    fill(workbook, true);

    var cells = firstRow(bytes(workbook), "a.xlsx");

    assertThat(cells.get(3)).isEqualTo("2026-01-05");
  }
}
