package com.sairo.be.domain.migration.service.parser;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class SheetAccumulator {

  private static final int HEADER_MAX_LENGTH = 200;
  private static final BitSet NO_DROPPED = new BitSet();
  private static final List<String> PHONE_HEADER_KEYWORDS =
      List.of("전화", "연락처", "휴대", "핸드폰", "모바일", "phone", "tel", "mobile", "cell");

  private final String name;
  private final boolean keepRows;
  private final List<ParsedRow> rawRows = new ArrayList<>();
  private List<String> headerCells;
  private BitSet phoneHeaderColumns = new BitSet();
  private int dataRowCount;
  private int columnCount;
  private long retainedCharacters;
  private final List<Integer> paddedColumns = new ArrayList<>();
  private final List<Integer> candidatePaddedColumns = new ArrayList<>();
  private final Map<BitSet, BitSet> internedDropped = new HashMap<>();

  SheetAccumulator(String name, boolean keepRows) {
    this.name = name;
    this.keepRows = keepRows;
  }

  void addRow(int rowNumber, List<String> rawCells) {
    addRow(rowNumber, rawCells, null);
  }

  void addRow(int rowNumber, List<String> rawCells, Map<Integer, String> rawPadded) {
    List<String> cells = new ArrayList<>(rawCells.size());
    int lastIndex = -1;
    for (int i = 0; i < rawCells.size(); i++) {
      String value = clean(rawCells.get(i));
      if (value != null && value.length() > SpreadsheetParser.MAX_CELL_CHARACTERS) {
        throw new BusinessException(ErrorCode.IMPORT_LIMIT_EXCEEDED);
      }
      cells.add(value);
      if (value != null) {
        lastIndex = i;
      }
    }
    if (lastIndex < 0) {
      return;
    }
    if (lastIndex >= SpreadsheetParser.MAX_COLUMNS) {
      throw new BusinessException(ErrorCode.IMPORT_LIMIT_EXCEEDED);
    }
    columnCount = Math.max(columnCount, lastIndex + 1);
    List<String> trimmed = new ArrayList<>(cells.subList(0, lastIndex + 1));
    if (headerCells == null) {
      headerCells = trimmed;
      phoneHeaderColumns = phoneHeaderColumns(trimmed);
      return;
    }
    dataRowCount++;
    if (dataRowCount > SpreadsheetParser.MAX_ROWS) {
      throw new BusinessException(ErrorCode.IMPORT_LIMIT_EXCEEDED);
    }
    if (keepRows) {
      for (String value : trimmed) {
        retainedCharacters += value == null ? 0 : value.length();
      }
      BitSet dropped = new BitSet();
      Map<Integer, String> padded = cleanPadded(rawPadded, trimmed.size(), dropped);
      if (retainedCharacters > SpreadsheetParser.MAX_RETAINED_CHARACTERS) {
        throw new BusinessException(ErrorCode.IMPORT_LIMIT_EXCEEDED);
      }
      rawRows.add(new ParsedRow(rowNumber, trimmed, padded, intern(dropped)));
    }
  }

  ParsedSheet finish() {
    if (headerCells == null) {
      return null;
    }
    List<String> headers = uniqueHeaders();
    List<ParsedRow> rows = new ArrayList<>(rawRows.size());
    for (ParsedRow raw : rawRows) {
      List<String> padded = new ArrayList<>(columnCount);
      for (int i = 0; i < columnCount; i++) {
        padded.add(raw.cell(i));
      }
      rows.add(
          new ParsedRow(raw.rowNumber(), padded, raw.paddedCells(), raw.droppedPaddedColumns()));
    }
    return new ParsedSheet(name, dataRowCount, columnCount, headers, rows);
  }

  private List<String> uniqueHeaders() {
    List<String> headers = new ArrayList<>(columnCount);
    Set<String> used = new HashSet<>();
    for (int i = 0; i < columnCount; i++) {
      String base = i < headerCells.size() ? headerCells.get(i) : null;
      if (base == null) {
        base = "열" + (i + 1);
      }
      if (base.length() > HEADER_MAX_LENGTH - 6) {
        base = base.substring(0, HEADER_MAX_LENGTH - 6);
      }
      String candidate = base;
      int suffix = 2;
      while (!used.add(candidate)) {
        candidate = base + " (" + suffix++ + ")";
      }
      headers.add(candidate);
    }
    return headers;
  }

  private Map<Integer, String> cleanPadded(
      Map<Integer, String> rawPadded, int width, BitSet dropped) {
    if (rawPadded == null || rawPadded.isEmpty()) {
      return Map.of();
    }
    Map<Integer, String> result = new HashMap<>();
    for (int column = 0; column < width; column++) {
      String cleaned = clean(rawPadded.get(column));
      if (cleaned == null) {
        continue;
      }
      if (admit(column)) {
        result.put(column, cleaned);
      } else {
        dropped.set(column);
      }
    }
    return result.isEmpty() ? Map.of() : Map.copyOf(result);
  }

  private boolean admit(int column) {
    List<Integer> columns = phoneCandidate(column) ? candidatePaddedColumns : paddedColumns;
    if (columns.contains(column)) {
      return true;
    }
    if (columns.size() >= SpreadsheetParser.MAX_PADDED_COLUMNS) {
      return false;
    }
    columns.add(column);
    return true;
  }

  private boolean phoneCandidate(int column) {
    return phoneHeaderColumns.get(column);
  }

  private static BitSet phoneHeaderColumns(List<String> headers) {
    BitSet result = new BitSet();
    for (int column = 0; column < headers.size(); column++) {
      String header = headers.get(column);
      if (header == null) {
        continue;
      }
      String lower = header.toLowerCase(Locale.ROOT);
      for (String keyword : PHONE_HEADER_KEYWORDS) {
        if (lower.contains(keyword)) {
          result.set(column);
          break;
        }
      }
    }
    return result;
  }

  private BitSet intern(BitSet dropped) {
    if (dropped.isEmpty()) {
      return NO_DROPPED;
    }
    return internedDropped.computeIfAbsent(dropped, key -> key);
  }

  private static String clean(String value) {
    if (value == null) {
      return null;
    }
    String stripped = value.replace(' ', ' ').strip();
    return stripped.isEmpty() ? null : stripped;
  }
}
