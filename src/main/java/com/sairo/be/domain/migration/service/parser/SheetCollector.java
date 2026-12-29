package com.sairo.be.domain.migration.service.parser;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.util.ArrayList;
import java.util.List;

final class SheetCollector implements SheetRows {

  private final String keepSheet;
  private final List<ParsedSheet> sheets = new ArrayList<>();
  private int started;
  private SheetAccumulator current;

  SheetCollector(String keepSheet) {
    this.keepSheet = keepSheet;
  }

  @Override
  public void start(String name) {
    if (++started > SpreadsheetParser.MAX_SHEETS) {
      throw new BusinessException(ErrorCode.IMPORT_LIMIT_EXCEEDED);
    }
    current = new SheetAccumulator(name, keepSheet != null && keepSheet.equals(name));
  }

  @Override
  public void row(int rowNumber, List<String> cells) {
    current.addRow(rowNumber, cells);
  }

  @Override
  public void end() {
    ParsedSheet sheet = current.finish();
    if (sheet != null) {
      sheets.add(sheet);
    }
  }

  List<ParsedSheet> sheets() {
    return sheets;
  }
}
