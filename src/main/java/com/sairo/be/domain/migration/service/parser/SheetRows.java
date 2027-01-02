package com.sairo.be.domain.migration.service.parser;

import java.util.List;

public interface SheetRows {

  void start(String sheetName);

  void row(int rowNumber, List<String> cells);

  void end();
}
