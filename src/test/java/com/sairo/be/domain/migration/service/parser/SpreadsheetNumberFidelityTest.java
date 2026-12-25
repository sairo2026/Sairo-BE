package com.sairo.be.domain.migration.service.parser;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.time.LocalDate;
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

  private static void fill(Workbook workbook) {
    Sheet sheet = workbook.createSheet("Sheet1");
    Row header = sheet.createRow(0);
    header.createCell(0).setCellValue("날짜");
    Row row = sheet.createRow(1);
    CellStyle date = workbook.createCellStyle();
    date.setDataFormat(workbook.createDataFormat().getFormat("yyyy-mm-dd"));
    Cell day = row.createCell(0);
    day.setCellValue(
        org.apache.poi.ss.usermodel.DateUtil.getExcelDate(
            LocalDate.of(2026, 1, 5).atStartOfDay(), true));
    day.setCellStyle(date);
  }

  private static java.util.List<String> firstRow(byte[] content, String name) {
    return SpreadsheetParser.parse(content, name, "Sheet1").sheets().get(0).rows().get(0).cells();
  }

  @Test
  void XLSX의_1904_날짜_체계는_같은_날짜로_읽는다() throws Exception {
    XSSFWorkbook workbook = new XSSFWorkbook();
    var ct = workbook.getCTWorkbook();
    (ct.isSetWorkbookPr() ? ct.getWorkbookPr() : ct.addNewWorkbookPr()).setDate1904(true);
    fill(workbook);

    var cells = firstRow(bytes(workbook), "a.xlsx");

    assertThat(cells.get(0)).isEqualTo("2026-01-05");
  }
}
