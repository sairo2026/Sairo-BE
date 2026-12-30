package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

class StandardReimportBooksTest {
  @Test
  void 공개_입력_양식의_열_순서나_서식이_바뀌면_변환표도_검토한다() throws Exception {
    try (var input = getClass().getResourceAsStream("/import/standard-template.xlsx")) {
      assertThat(input).isNotNull();
      assertThat(
              HexFormat.of()
                  .formatHex(MessageDigest.getInstance("SHA-256").digest(input.readAllBytes())))
          .isEqualTo("2b20f948959340a0df6336656ffe0b49263e31ebbee8d3b2549321fde70bf02f");
    }
  }

  @Test
  void 긴_문자열을_분권하고_열별_제외와_시트별_합계를_대사한다() throws Exception {
    var output = new ByteArrayOutputStream();
    var counts = new LinkedHashMap<String, Long>();
    var row = mock(ResultSet.class);
    when(row.getString("name")).thenReturn("합성");
    when(row.getObject("name")).thenReturn("합성");
    when(row.getObject("phone")).thenReturn("00012345678");
    var text = "=1+1" + "<&>".repeat(10000);
    when(row.getObject("memo")).thenReturn(text);
    try (var zip = new ZipOutputStream(output);
        var books = new StandardReimportBooks(zip, counts)) {
      var target = StandardReimportBooks.Kind.CUSTOMER;
      for (int i = 1; i <= 18; i++) {
        when(row.getObject("id")).thenReturn((long) i);
        books.accept(target, row);
      }
      when(row.getObject("memo")).thenReturn("a".repeat(32768));
      books.accept(target, row);
      when(row.getObject("deleted_at")).thenReturn(1L);
      books.accept(target, row);
      assertThat(books.finish())
          .containsEntry("customer.read", 20L)
          .containsEntry("customer.written", 18L)
          .containsEntry("customer.excluded.invalidCell.memo", 1L)
          .containsEntry("customer.excluded.archived", 1L);
    }
    assertThat(counts)
        .hasSize(2)
        .containsEntry("reimport/SAIRO-1.xlsx", 17L)
        .containsEntry("reimport/SAIRO-2.xlsx", 1L);
    int seen = 0;
    try (var input = new ZipInputStream(new ByteArrayInputStream(output.toByteArray()))) {
      while (input.getNextEntry() != null) {
        var bytes = input.readAllBytes();
        assertThat((long) bytes.length).isLessThan(SpreadsheetParser.MAX_BYTES);
        var parsed = SpreadsheetParser.parse(bytes, "표준.xlsx", "고객");
        for (var customer : parsed.find("고객").orElseThrow().rows()) {
          assertThat(customer.cell(0)).isEqualTo(String.valueOf(++seen));
          assertThat(customer.cell(3)).isEqualTo("00012345678");
          assertThat(customer.cell(6)).isEqualTo(text);
        }
      }
    }
    assertThat(seen).isEqualTo(18);
  }
}
