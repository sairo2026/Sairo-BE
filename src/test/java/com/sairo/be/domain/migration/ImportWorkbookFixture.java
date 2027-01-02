package com.sairo.be.domain.migration;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

public final class ImportWorkbookFixture {
  private ImportWorkbookFixture() {}

  public static byte[] template(String variant) throws IOException {
    try (var source =
        Objects.requireNonNull(
            ImportWorkbookFixture.class.getResourceAsStream(
                "/import/" + variant + "-template.xlsx"))) {
      return source.readAllBytes();
    }
  }

  public static byte[] filled(
      String variant, List<List<Object>> customers, List<List<Object>> properties)
      throws IOException {
    try (var book = new XSSFWorkbook(new java.io.ByteArrayInputStream(template(variant)));
        var bytes = new ByteArrayOutputStream()) {
      append(book, "고객", customers);
      append(book, "매물", properties);
      book.write(bytes);
      return bytes.toByteArray();
    }
  }

  private static void append(XSSFWorkbook book, String name, List<List<Object>> rows) {
    var sheet = book.getSheet(name);
    for (var cells : rows) {
      var row = sheet.createRow(sheet.getLastRowNum() + 1);
      for (int i = 0; i < cells.size(); i++) {
        var cell = row.createCell(i);
        if (cells.get(i) instanceof Number number) {
          cell.setCellValue(number.doubleValue());
        } else {
          cell.setCellValue((String) cells.get(i));
        }
      }
    }
  }
}
