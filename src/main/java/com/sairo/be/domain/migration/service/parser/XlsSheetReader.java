package com.sairo.be.domain.migration.service.parser;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;

final class XlsSheetReader {

  private XlsSheetReader() {}

  static void read(byte[] content, SheetCollector collector) throws IOException {
    try (POIFSFileSystem fileSystem = new POIFSFileSystem(new ByteArrayInputStream(content));
        HSSFWorkbook workbook = new HSSFWorkbook(fileSystem)) {
      for (int index = 0; index < workbook.getNumberOfSheets(); index++) {
        Sheet sheet = workbook.getSheetAt(index);
        CellValues.PaddingFormats formats = new CellValues.PaddingFormats();
        SheetAccumulator accumulator = collector.start(sheet.getSheetName());
        for (Row row : sheet) {
          List<String> cells = new ArrayList<>();
          Map<Integer, String> padded = new HashMap<>();
          int last = Math.max(row.getLastCellNum(), 0);
          for (int column = 0; column < last; column++) {
            cells.add(value(row.getCell(column), column, padded, formats));
          }
          accumulator.addRow(row.getRowNum() + 1, cells, padded);
        }
        collector.finish(accumulator);
      }
    }
  }

  private static String value(
      Cell cell, int column, Map<Integer, String> padded, CellValues.PaddingFormats formats) {
    if (cell == null) {
      return null;
    }
    CellType type =
        cell.getCellType() == CellType.FORMULA
            ? cell.getCachedFormulaResultType()
            : cell.getCellType();
    return switch (type) {
      case STRING -> cell.getStringCellValue();
      case NUMERIC -> {
        double number = cell.getNumericCellValue();
        if (DateUtil.isCellDateFormatted(cell)) {
          yield CellValues.date(number);
        }
        String zeroPadded = formats.zeroPadded(number, cell.getCellStyle().getDataFormatString());
        if (zeroPadded != null) {
          padded.put(column, zeroPadded);
        }
        yield CellValues.plain(number);
      }
      case BOOLEAN -> String.valueOf(cell.getBooleanCellValue());
      default -> null;
    };
  }
}
