package com.sairo.be.domain.migration.service.parser;

import java.util.BitSet;
import java.util.List;
import java.util.Map;

public record ParsedRow(
    int rowNumber,
    List<String> cells,
    Map<Integer, String> paddedCells,
    BitSet droppedPaddedColumns) {

  private static final BitSet NONE = new BitSet();

  public ParsedRow(int rowNumber, List<String> cells) {
    this(rowNumber, cells, Map.of(), NONE);
  }

  public ParsedRow(int rowNumber, List<String> cells, Map<Integer, String> paddedCells) {
    this(rowNumber, cells, paddedCells, NONE);
  }

  public String cell(int index) {
    return index >= 0 && index < cells.size() ? cells.get(index) : null;
  }

  public String phoneCell(int index) {
    String padded = paddedCells.get(index);
    return padded != null ? padded : cell(index);
  }

  public boolean paddingLost(int index) {
    return index >= 0 && droppedPaddedColumns.get(index);
  }
}
