package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.service.StandardReimportBooks.Book;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipOutputStream;

/** 한 종류씩 스트리밍하여 원본 대조 행이 반입용 시트에 섞이지 않게 한다. */
final class ReimportWorkbook implements AutoCloseable {
  private final ReimportSheets kind;
  private final ZipOutputStream zip;
  private final Map<String, Long> files;
  private final Map<String, Long> stats = new LinkedHashMap<>();
  private final Map<String, String> columns = new LinkedHashMap<>();
  private final ImportRowNormalizer normalizer;
  private Book book;
  private int volume;
  private int rows;
  private int length;

  ReimportWorkbook(
      ReimportSheets kind,
      ZipOutputStream zip,
      Map<String, Long> files,
      ImportRowNormalizer normalizer) {
    this.kind = kind;
    this.zip = zip;
    this.files = files;
    this.normalizer = normalizer;
    for (String key :
        new String[] {"read", "excluded", "unsupported", "failed", "written", "normalized"}) {
      stats.put(key, 0L);
    }
    if (kind.type != null) {
      var fields = ImportTargetFields.forType(kind.type);
      for (var match : new RuleBasedHeaderMappingSuggester().suggest(fields, kind.headers)) {
        columns.put(match.targetField(), match.sourceColumn());
      }
      if (columns.size() != kind.headers.size()) {
        throw new IllegalStateException("회수본의 반입 열을 확인해 주세요.");
      }
    }
  }

  private void increment(String key) {
    stats.merge(key, 1L, Long::sum);
  }

  private void reject(String reason) {
    increment(reason.substring(0, reason.indexOf('.')));
    increment(reason);
  }

  private boolean valid(String[] cells) {
    if (kind == ReimportSheets.SOURCE_IDS
        && (ImportSensitiveColumns.looksLikeSecretFor(
                ImportTargetFields.CUSTOMER_SOURCE_ID, cells[2])
            || ImportSensitiveColumns.looksLikeSecretFor(
                ImportTargetFields.CUSTOMER_SOURCE_ID, cells[3]))) {
      reject("excluded.sensitiveSource");
      return false;
    }
    if (kind.type == null) return true;
    var raw = new LinkedHashMap<String, String>();
    int i = 0;
    for (String field : columns.keySet()) raw.put(field, cells[i++]);
    var row = normalizer.normalize(kind.type, raw, columns);
    if (row.hasError()) {
      reject("failed.invalidInput");
      return false;
    }
    if (row.hasWarning()
        || !row.unitConversions().isEmpty()
        || raw.entrySet().stream()
            .anyMatch(
                e ->
                    e.getValue() != null
                        && !e.getValue()
                            .equals(StandardReimportBooks.value(row.values().get(e.getKey()))))) {
      increment("normalized");
    }
    return true;
  }

  void accept(ResultSet result) throws SQLException, IOException {
    increment("read");
    String reason = result.getString("disposition");
    if (reason != null) {
      reject(reason);
      return;
    }
    String[] cells = new String[kind.headers.size()];
    int size = 0;
    for (int i = 0; i < cells.length; i++) {
      String value = StandardReimportBooks.value(result.getObject(i + 1));
      if (value == null) continue;
      if (!StandardReimportBooks.fits(value)) {
        reject("failed.invalidCell");
        return;
      }
      cells[i] = value;
      size += value.length();
    }
    if (!valid(cells)) return;
    if (kind == ReimportSheets.CONTACTS) {
      String role = cells[kind.headers.indexOf("역할")];
      if (!"OWNER".equals(role) && !"OCCUPANT".equals(role)) {
        reject("unsupported.role");
        return;
      }
      increment("reference." + role);
    }
    if (kind == ReimportSheets.CONTRACT) {
      if (cells[kind.headers.indexOf("임대인고객번호")] == null) increment("unlinked.seller");
      if (cells[kind.headers.indexOf("임차인고객번호")] == null) increment("unlinked.buyer");
    }
    if (rows >= StandardReimportBooks.MAX_ROWS || length + size > StandardReimportBooks.MAX_TEXT)
      flush();
    if (book == null) start();
    var row = book.getSheetAt(0).createRow(++rows);
    for (int i = 0; i < cells.length; i++) {
      if (cells[i] != null) row.createCell(i).setCellValue(cells[i]);
    }
    length += size;
    increment("written");
  }

  private void start() {
    book = new Book();
    var sheet = book.createSheet(kind.sheet);
    sheet.createFreezePane(0, 1);
    var header = sheet.createRow(0);
    var style = book.createCellStyle();
    style.setDataFormat(book.createDataFormat().getFormat("@"));
    for (int i = 0; i < kind.headers.size(); i++) {
      header.createCell(i).setCellValue(kind.headers.get(i));
      sheet.setColumnWidth(i, 22 * 256);
      sheet.setDefaultColumnStyle(i, style);
    }
  }

  private void flush() throws IOException {
    if (book == null) return;
    String path = kind.path + "-" + (++volume) + ".xlsx";
    try (var part = book) {
      book = null;
      StandardReimportBooks.writeBook(zip, part, path);
      files.put(path, (long) rows);
    }
    rows = 0;
    length = 0;
  }

  Map<String, Long> finish() throws IOException {
    flush();
    if (stats.get("read")
        != stats.get("written")
            + stats.get("failed")
            + stats.get("excluded")
            + stats.get("unsupported")) {
      throw new IllegalStateException("회수본의 행 수가 일치하지 않습니다.");
    }
    long reference = kind.type == null ? stats.get("written") : 0L;
    long missing = stats.get("read") - stats.get("written");
    stats.put("referenceOnly", reference);
    stats.put("notWritten", missing);
    stats.put("notForReimport", missing + reference);
    if (kind == ReimportSheets.CONTACTS
        && stats.getOrDefault("reference.OWNER", 0L) + stats.getOrDefault("reference.OCCUPANT", 0L)
            != reference) {
      throw new IllegalStateException("관계 대조표의 역할별 행 수가 일치하지 않습니다.");
    }
    return Map.copyOf(stats);
  }

  @Override
  public void close() throws IOException {
    if (book != null) book.close();
  }
}
