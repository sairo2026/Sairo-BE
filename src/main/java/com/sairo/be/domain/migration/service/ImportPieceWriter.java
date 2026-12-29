package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.service.parser.SheetRows;
import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.QuoteMode;

final class ImportPieceWriter implements SheetRows {

  static final int MAX_ROWS = 1_000_000;
  private static final int PIECE_CHARACTERS = 3_000_000;
  private static final CSVFormat FORMAT =
      CSVFormat.DEFAULT
          .builder()
          .setQuoteMode(QuoteMode.ALL_NON_NULL)
          .setRecordSeparator("\n")
          .get();

  record Piece(
      int number, String sheetName, int firstRow, int lastRow, int rowCount, String content) {

    byte[] bytes() {
      return content.getBytes(StandardCharsets.UTF_8);
    }
  }

  private final Consumer<Piece> sink;
  private String sheetName;
  private List<String> header;
  private StringBuilder buffer;
  private CSVPrinter printer;
  private int pieces;
  private int rows;
  private int pieceRows;
  private int firstRow;
  private int lastRow;

  ImportPieceWriter(Consumer<Piece> sink) {
    this.sink = sink;
  }

  int pieces() {
    return pieces;
  }

  int rows() {
    return rows;
  }

  @Override
  public void start(String name) {
    sheetName = name;
    header = null;
    pieceRows = 0;
  }

  @Override
  public void row(int rowNumber, List<String> cells) {
    int width = width(cells);
    if (width == 0) {
      return;
    }
    if (width > SpreadsheetParser.MAX_COLUMNS) {
      throw new BusinessException(ErrorCode.IMPORT_LIMIT_EXCEEDED);
    }
    List<String> kept = cells.subList(0, width).stream().map(ImportPieceWriter::cell).toList();
    if (header == null) {
      header = kept;
      return;
    }
    if (++rows > MAX_ROWS) {
      throw new BusinessException(ErrorCode.IMPORT_LIMIT_EXCEEDED);
    }
    if (pieceRows == 0) {
      buffer = new StringBuilder();
      printer = open(buffer);
      print(header);
      firstRow = rowNumber;
    }
    print(kept);
    lastRow = rowNumber;
    if (++pieceRows == SpreadsheetParser.MAX_ROWS || buffer.length() >= PIECE_CHARACTERS) {
      flush();
    }
  }

  @Override
  public void end() {
    if (pieceRows > 0) {
      flush();
    }
  }

  private void flush() {
    sink.accept(new Piece(++pieces, sheetName, firstRow, lastRow, pieceRows, buffer.toString()));
    pieceRows = 0;
    buffer = null;
    printer = null;
  }

  private static String cell(String value) {
    if (value == null) {
      return "";
    }
    if (value.strip().length() > SpreadsheetParser.MAX_CELL_CHARACTERS) {
      throw new BusinessException(ErrorCode.IMPORT_LIMIT_EXCEEDED);
    }
    return SpreadsheetParser.csvCell(value);
  }

  private void print(List<String> cells) {
    try {
      printer.printRecord(cells);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static CSVPrinter open(StringBuilder target) {
    try {
      return new CSVPrinter(target, FORMAT);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static int width(List<String> cells) {
    for (int index = cells.size() - 1; index >= 0; index--) {
      String value = cells.get(index);
      if (value != null && !value.replace('\u00A0', ' ').isBlank()) {
        return index + 1;
      }
    }
    return 0;
  }
}
