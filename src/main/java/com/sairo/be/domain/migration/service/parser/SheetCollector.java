package com.sairo.be.domain.migration.service.parser;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.util.ArrayList;
import java.util.List;

final class SheetCollector {

  private final String keepSheet;
  private final List<ParsedSheet> sheets = new ArrayList<>();
  private int started;

  SheetCollector(String keepSheet) {
    this.keepSheet = keepSheet;
  }

  SheetAccumulator start(String name) {
    if (++started > SpreadsheetParser.MAX_SHEETS) {
      throw new BusinessException(ErrorCode.IMPORT_LIMIT_EXCEEDED);
    }
    return new SheetAccumulator(name, keepSheet != null && keepSheet.equals(name));
  }

  void finish(SheetAccumulator accumulator) {
    ParsedSheet sheet = accumulator.finish();
    if (sheet != null) {
      sheets.add(sheet);
    }
  }

  List<ParsedSheet> sheets() {
    return sheets;
  }
}
