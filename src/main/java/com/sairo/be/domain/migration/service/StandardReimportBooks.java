package com.sairo.be.domain.migration.service;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** 전체 회수본의 두 입력 시트. 반환 CSV, 관계 및 첨부는 원래 범위로 별도 보존한다. */
final class StandardReimportBooks implements AutoCloseable {
  private static final String TEMPLATE = "/import/standard-template.xlsx";
  static final int MAX_ROWS = 5000;
  static final int MAX_TEXT = 512_000;

  enum Kind {
    CUSTOMER(
        "customer",
        List.of("id", "name", "is_corporation", "phone", "secondary_phone", "email", "memo")),
    PROPERTY(
        "property",
        List.of(
            "id",
            "name",
            "address",
            "address_detail",
            "exclusive_area_sqm",
            "common_area_sqm",
            "supply_area_sqm",
            "land_area_sqm",
            "gross_floor_area_sqm",
            "move_in_date",
            "move_in_negotiable",
            "maintenance_fee_amount",
            "maintenance_fee_items",
            "occupancy_status",
            "description",
            "memo"));
    final String table;
    final List<String> columns;

    Kind(String table, List<String> columns) {
      this.table = table;
      this.columns = columns;
    }
  }

  // 반복 문자열도 가져오기 압축 비율 보호에 걸리지 않도록 안쪽 XLSX를 무압축으로 쓴다.
  static final class Book extends SXSSFWorkbook {
    Book() {
      super(32);
      getXSSFWorkbook().getProperties().getCoreProperties().setCreator("");
      setCompressTempFiles(true);
      // 분권된 파일은 ZIP32 한도보다 작다. 기존 업로더의 스트림 판독과 호환한다.
      setZip64Mode(org.apache.commons.compress.archivers.zip.Zip64Mode.Never);
    }

    @Override
    protected ZipArchiveOutputStream createArchiveOutputStream(OutputStream output) {
      var archive = super.createArchiveOutputStream(output);
      archive.setLevel(Deflater.NO_COMPRESSION);
      return archive;
    }
  }

  private final ZipOutputStream zip;
  private final Map<String, Long> counts;
  private final Map<String, Long> stats = new LinkedHashMap<>();
  private final Map<Kind, Integer> positions = new HashMap<>();
  private Book book;
  private int volumes;
  private int rows;
  private int textLength;

  StandardReimportBooks(ZipOutputStream zip, Map<String, Long> counts) {
    this.zip = zip;
    this.counts = counts;
  }

  private void start() throws IOException {
    // 원본 XML은 네임스페이스 접두사가 있어 SXSSF가 직접 이어 쓸 수 없다.
    // 공개 양식에서 시트 이름과 순서, 열 제목·폭·서식을 가져와 새 스트림을 만든다.
    try (var input = Objects.requireNonNull(getClass().getResourceAsStream(TEMPLATE));
        var template = new XSSFWorkbook(input)) {
      book = new Book();
      for (Kind kind : Kind.values()) {
        var original = template.getSheetAt(kind.ordinal());
        if (original.getLastRowNum() != 0
            || original.getRow(0).getLastCellNum() != kind.columns.size()) {
          throw new IllegalStateException("표준 양식 열이 일치하지 않습니다.");
        }
        var target = book.createSheet(original.getSheetName());
        target.createFreezePane(0, 1);
        var row = target.createRow(0);
        row.setHeight(original.getRow(0).getHeight());
        for (int i = 0; i < kind.columns.size(); i++) {
          var source = original.getRow(0).getCell(i);
          var header = row.createCell(i);
          header.setCellValue(source.getStringCellValue());
          var style = book.getXSSFWorkbook().createCellStyle();
          style.cloneStyleFrom(source.getCellStyle());
          header.setCellStyle(style);
          target.setColumnWidth(i, original.getColumnWidth(i));
          var column = original.getColumnStyle(i);
          if (column != null) {
            var copy = book.getXSSFWorkbook().createCellStyle();
            copy.cloneStyleFrom(column);
            target.setDefaultColumnStyle(i, copy);
          }
        }
      }
    }
  }

  static String value(Object cell) {
    if (cell == null) return null;
    if (cell instanceof Boolean b) return b ? "예" : "아니오";
    if (cell instanceof BigDecimal amount) return amount.toPlainString();
    return cell.toString();
  }

  static boolean fits(String value) {
    return value.length() <= 32767
        && value
            .codePoints()
            .noneMatch(c -> (c < 32 && c != 9 && c != 10 && c != 13) || c == 0xfffe || c == 0xffff);
  }

  private void increment(String key) {
    stats.merge(key, 1L, Long::sum);
  }

  void accept(Kind kind, ResultSet result) throws SQLException, IOException {
    String prefix = kind.table + ".";
    increment(prefix + "read");
    if (result.getObject("deleted_at") != null) {
      increment(prefix + "excluded.archived");
      return;
    }
    String name = result.getString("name");
    if (name == null || name.isBlank()) {
      increment(prefix + "excluded.nameMissing");
      return;
    }
    if (kind == Kind.PROPERTY
        && result.getBoolean("move_in_negotiable")
        && result.getObject("move_in_date") != null) {
      increment(prefix + "excluded.conflictingMoveIn");
      return;
    }
    String[] values = new String[kind.columns.size()];
    int length = 0;
    for (int i = 0; i < values.length; i++) {
      String field = kind.columns.get(i);
      String v = value(result.getObject(field));
      if (v == null) continue;
      if (!fits(v)) {
        increment(prefix + "excluded.invalidCell." + field);
        return;
      }
      values[i] = v;
      length += v.length();
    }
    if (rows >= MAX_ROWS || textLength + length > MAX_TEXT) flushPart();
    if (book == null) start();
    var row = book.getSheetAt(kind.ordinal()).createRow(positions.merge(kind, 1, Integer::sum));
    for (int i = 0; i < values.length; i++) {
      if (values[i] == null) continue;
      // 문자열 셀은 수식으로 평가되지 않는다. ID와 연락처의 표기도 보존한다.
      row.createCell(i).setCellValue(values[i]);
      increment(prefix + "present." + kind.columns.get(i));
    }
    rows++;
    textLength += length;
    increment(prefix + "written");
  }

  private void flushPart() throws IOException {
    if (book == null) return;
    String path = "reimport/SAIRO-" + (++volumes) + ".xlsx";
    try (var part = book) {
      book = null;
      writeBook(zip, part, path);
      counts.put(path, (long) rows);
    }
    rows = 0;
    textLength = 0;
    positions.clear();
  }

  static void writeBook(ZipOutputStream zip, Book part, String path) throws IOException {
    zip.putNextEntry(new ZipEntry(path));
    part.write(
        new FilterOutputStream(zip) {
          @Override
          public void write(byte[] data, int offset, int size) throws IOException {
            out.write(data, offset, size);
          }

          @Override
          public void close() throws IOException {
            flush();
          }
        });
    zip.closeEntry();
  }

  Map<String, Long> finish() throws IOException {
    if (book == null && volumes == 0) start();
    flushPart();
    return Map.copyOf(stats);
  }

  @Override
  public void close() throws IOException {
    if (book != null) book.close();
  }
}
