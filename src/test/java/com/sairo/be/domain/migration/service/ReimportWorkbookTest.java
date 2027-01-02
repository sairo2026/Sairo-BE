package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

class ReimportWorkbookTest {
  private record Result(Map<String, Long> stats, Map<String, Long> files, byte[] data) {}

  private Result write(ReimportSheets kind, Object... values) throws Exception {
    var bytes = new ByteArrayOutputStream();
    var files = new LinkedHashMap<String, Long>();
    Map<String, Long> stats;
    assertThat(values).hasSize(kind.headers.size());
    try (var zip = new ZipOutputStream(bytes);
        var books = new ReimportWorkbook(kind, zip, files, new ImportRowNormalizer())) {
      var result = mock(ResultSet.class);
      when(result.getObject(anyInt())).thenAnswer(call -> values[call.<Integer>getArgument(0) - 1]);
      when(result.getString("disposition"))
          .thenReturn(null, "unsupported.test", "excluded.test", null);
      books.accept(result);
      books.accept(result);
      books.accept(result);
      values[0] = "x".repeat(32768);
      books.accept(result);
      stats = books.finish();
    }
    assertThat(stats)
        .containsEntry("read", 4L)
        .containsEntry("failed", 1L)
        .containsEntry("written", 1L)
        .containsEntry("notWritten", 3L)
        .containsEntry("referenceOnly", kind.type == null ? 1L : 0L)
        .containsEntry("notForReimport", kind.type == null ? 4L : 3L)
        .containsEntry("unsupported", 1L)
        .containsEntry("excluded", 1L);
    try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
      String file = kind.path + "-1.xlsx";
      assertThat(zip.getNextEntry().getName()).isEqualTo(file);
      assertThat(files).containsOnlyKeys(file).containsEntry(file, 1L);
      byte[] data = zip.readAllBytes();
      assertThat(zip.getNextEntry()).isNull();
      try (var xlsx = new ZipInputStream(new ByteArrayInputStream(data))) {
        for (var entry = xlsx.getNextEntry(); entry != null; entry = xlsx.getNextEntry()) {
          String xml = new String(xlsx.readAllBytes(), StandardCharsets.UTF_8);
          assertThat(xml).doesNotContain("file:///", "TargetMode=\"External\"", "<f>");
          if (entry.getName().equals("docProps/core.xml")) {
            assertThat(xml).doesNotContainPattern("<dc:creator>[^<]+</dc:creator>");
          }
        }
      }
      return new Result(stats, files, data);
    }
  }

  private NormalizedRow roundTrip(ReimportSheets kind, Result export) {
    var sheet =
        SpreadsheetParser.parse(export.data(), "input.xlsx", kind.sheet)
            .find(kind.sheet)
            .orElseThrow();
    assertThat(sheet.headers()).isEqualTo(kind.headers);
    var suggestions =
        ImportSuggestionRefiner.refine(
            new RuleBasedHeaderMappingSuggester()
                .suggest(ImportTargetFields.forType(kind.type), sheet.headers()),
            sheet);
    assertThat(suggestions).hasSize(kind.headers.size());
    var mapped = new LinkedHashMap<String, String>();
    suggestions.forEach(item -> mapped.put(item.sourceColumn(), item.targetField()));
    assertThat(ReimportSheets.verify(kind.type, sheet.headers(), mapped::get)).isTrue();
    var raw = new LinkedHashMap<String, String>();
    var headers = new LinkedHashMap<String, String>();
    for (var s : suggestions) {
      raw.put(
          s.targetField(), sheet.rows().getFirst().cell(sheet.headers().indexOf(s.sourceColumn())));
      headers.put(s.targetField(), s.sourceColumn());
    }
    var row = new ImportRowNormalizer().normalize(kind.type, raw, headers);
    assertThat(row.errorSummary()).isEmpty();
    return row;
  }

  @Test
  void 매물_회수_파일에_건물과_담당자와_0원_보증금을_유지한다() throws Exception {
    var kind = ReimportSheets.PROPERTY;
    var export =
        write(
            kind,
            "0004",
            "합성매물",
            null,
            null,
            30,
            null,
            null,
            null,
            null,
            null,
            false,
            0,
            null,
            "TENANT_OCCUPIED",
            null,
            "=1+1",
            "합성건물",
            "MONTHLY",
            null,
            0,
            990000,
            "합성담당");
    var row = roundTrip(kind, export);
    assertThat(row.sourceId()).isEqualTo("0004");
    assertThat(row.values())
        .containsEntry("propertyName", "합성매물")
        .containsEntry("propertyBuildingName", "합성건물")
        .containsEntry("propertyDealType", "MONTHLY")
        .containsEntry("propertyDepositAmount", 0L)
        .containsEntry("propertyMonthlyRentAmount", 990000L)
        .containsEntry("propertyManagerName", "합성담당")
        .containsEntry("propertyMemo", "=1+1");
  }

  @Test
  void 종료_계약은_만기와_실제종료일_및_양쪽_고객_번호를_구분한다() throws Exception {
    var kind = ReimportSheets.CONTRACT;
    var export =
        write(
            kind,
            "09",
            "04",
            "JEONSE",
            "2025-01-01",
            null,
            50000000L,
            null,
            "2025-01-07",
            "2025-01-07",
            "2027-01-06",
            true,
            "2026-01-05",
            "합성임대",
            "01000000000",
            "05",
            "합성임차",
            null,
            "06",
            "합성메모");
    var row = roundTrip(kind, export);
    assertThat(export.stats()).containsEntry("normalized", 1L);
    assertThat(row.values())
        .containsEntry("contractPropertySourceId", "04")
        .containsEntry("contractSellerSourceId", "05")
        .containsEntry("contractBuyerSourceId", "06")
        .containsEntry("contractSellerPhone", "010-0000-0000")
        .containsEntry("contractDepositAmount", 50000000L)
        .containsEntry("contractLeaseEndDate", java.time.LocalDate.of(2027, 1, 6))
        .containsEntry("contractEndedDate", java.time.LocalDate.of(2026, 1, 5));
  }

  @Test
  void 대조표는_관계와_원본번호의_앞자리_0을_보존하고_반입_폴더와_분리한다() throws Exception {
    var contacts = ReimportSheets.CONTACTS;
    var result = write(contacts, 1, 7, 8, "OCCUPANT", "2025-01-01", null, "합성점유", "0000000", null);
    assertThat(result.stats()).containsEntry("reference.OCCUPANT", 1L);
    var row =
        SpreadsheetParser.parse(result.data(), "input.xlsx", contacts.sheet)
            .find(contacts.sheet)
            .orElseThrow()
            .rows()
            .getFirst();
    assertThat(row.cell(7)).isEqualTo("0000000");
    var keys = ReimportSheets.SOURCE_IDS;
    var ids = write(keys, "CUSTOMER", 8, "합성", "0008");
    assertThat(ids.files()).containsOnlyKeys("reference-v2/source-ids-1.xlsx");
    assertThat(
            SpreadsheetParser.parse(ids.data(), "input.xlsx", keys.sheet)
                .find(keys.sheet)
                .orElseThrow()
                .rows()
                .getFirst()
                .cell(3))
        .isEqualTo("0008");
  }
}
