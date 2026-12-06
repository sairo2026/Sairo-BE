package com.sairo.be.domain.migration.service.parser;

import static com.sairo.be.support.SpreadsheetFixtures.csv;
import static com.sairo.be.support.SpreadsheetFixtures.row;
import static com.sairo.be.support.SpreadsheetFixtures.sheets;
import static com.sairo.be.support.SpreadsheetFixtures.xlsx;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

class SpreadsheetParserLimitTest {

  private static final String SST_HEAD =
      "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
          + "<sst xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">";

  private interface EntryWriter {
    void write(OutputStream out) throws IOException;
  }

  private static void assertRejected(Runnable action, ErrorCode expected) {
    assertThatThrownBy(action::run)
        .isInstanceOfSatisfying(
            BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(expected));
  }

  private static byte[] baseXlsx() {
    return xlsx(sheets("S", List.of(row("이름"), row("홍길동"))));
  }

  private static byte[] rewrite(byte[] xlsx, Map<String, EntryWriter> entries) {
    try {
      ByteArrayOutputStream buffer = new ByteArrayOutputStream();
      try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(xlsx));
          ZipOutputStream out = new ZipOutputStream(buffer)) {
        out.setLevel(Deflater.BEST_SPEED);
        for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
          if (entries.containsKey(entry.getName())) {
            continue;
          }
          out.putNextEntry(new ZipEntry(entry.getName()));
          in.transferTo(out);
          out.closeEntry();
        }
        for (Map.Entry<String, EntryWriter> extra : entries.entrySet()) {
          out.putNextEntry(new ZipEntry(extra.getKey()));
          extra.getValue().write(out);
          out.closeEntry();
        }
      }
      return buffer.toByteArray();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static EntryWriter zeros(long bytes) {
    return out -> {
      byte[] chunk = new byte[64 * 1024];
      for (long left = bytes; left > 0; left -= chunk.length) {
        out.write(chunk, 0, (int) Math.min(chunk.length, left));
      }
    };
  }

  private static EntryWriter sharedStrings(int count, int length) {
    return out -> {
      Random random = new Random(7);
      out.write(SST_HEAD.getBytes(StandardCharsets.UTF_8));
      StringBuilder text = new StringBuilder(length);
      for (int i = 0; i < count; i++) {
        text.setLength(0);
        text.append('s').append(i);
        while (text.length() < length) {
          text.append((char) ('a' + random.nextInt(26)));
        }
        out.write(("<si><t>" + text + "</t></si>").getBytes(StandardCharsets.UTF_8));
      }
      out.write("</sst>".getBytes(StandardCharsets.UTF_8));
    };
  }

  @Test
  void 시트가_50개면_읽고_51개면_거절한다() {
    Map<String, List<List<Object>>> fifty = new LinkedHashMap<>();
    for (int i = 0; i < SpreadsheetParser.MAX_SHEETS; i++) {
      fifty.put("S" + i, List.of(row("이름"), row("값")));
    }
    assertThat(SpreadsheetParser.parse(xlsx(fifty), "a.xlsx", null).sheets()).hasSize(50);

    Map<String, List<List<Object>>> fiftyOne = new LinkedHashMap<>(fifty);
    fiftyOne.put("S50", List.of(row("이름"), row("값")));
    assertRejected(
        () -> SpreadsheetParser.parse(xlsx(fiftyOne), "a.xlsx", null),
        ErrorCode.IMPORT_LIMIT_EXCEEDED);
  }

  @Test
  void 셀이_32767자면_읽고_넘으면_거절한다() {
    String longest = "가".repeat(SpreadsheetParser.MAX_CELL_CHARACTERS);
    assertThat(
            SpreadsheetParser.parse(csv("메모", longest), "a.csv", "Sheet1")
                .sheets()
                .get(0)
                .rows()
                .get(0)
                .cell(0))
        .hasSize(SpreadsheetParser.MAX_CELL_CHARACTERS);

    assertRejected(
        () -> SpreadsheetParser.parse(csv("메모", longest + "가"), "a.csv", "Sheet1"),
        ErrorCode.IMPORT_LIMIT_EXCEEDED);
  }

  @Test
  void 압축을_푼_항목_하나가_크기_한도를_넘으면_거절한다() {
    byte[] content =
        rewrite(
            baseXlsx(),
            Map.of("xl/media/large.bin", zeros(SpreadsheetParser.MAX_ZIP_ENTRY_BYTES + 1)));

    assertRejected(
        () -> SpreadsheetParser.parse(content, "a.xlsx", null), ErrorCode.IMPORT_LIMIT_EXCEEDED);
  }

  @Test
  void 압축을_푼_전체_크기가_한도를_넘으면_거절한다() {
    long each = SpreadsheetParser.MAX_ZIP_TOTAL_BYTES / 3 + 1024;
    Map<String, EntryWriter> entries = new LinkedHashMap<>();
    for (int i = 0; i < 3; i++) {
      entries.put("xl/media/part" + i + ".bin", zeros(each));
    }
    byte[] content = rewrite(baseXlsx(), entries);

    assertRejected(
        () -> SpreadsheetParser.parse(content, "a.xlsx", null), ErrorCode.IMPORT_LIMIT_EXCEEDED);
  }

  @Test
  void 압축_항목_수가_한도를_넘으면_거절한다() {
    Map<String, EntryWriter> entries = new LinkedHashMap<>();
    for (int i = 0; i < SpreadsheetParser.MAX_ZIP_ENTRIES; i++) {
      entries.put("xl/media/item" + i + ".bin", out -> out.write(1));
    }
    byte[] content = rewrite(baseXlsx(), entries);

    assertRejected(
        () -> SpreadsheetParser.parse(content, "a.xlsx", null), ErrorCode.IMPORT_LIMIT_EXCEEDED);
  }

  @Test
  void 공유_문자열_개수가_한도를_넘으면_거절한다() {
    byte[] content =
        rewrite(
            baseXlsx(),
            Map.of(
                "xl/sharedStrings.xml",
                sharedStrings(SpreadsheetParser.MAX_SHARED_STRINGS + 1, 8)));

    assertRejected(
        () -> SpreadsheetParser.parse(content, "a.xlsx", null), ErrorCode.IMPORT_LIMIT_EXCEEDED);
  }

  @Test
  void 공유_문자열_전체_길이가_한도를_넘으면_거절한다() {
    int length = (int) (SpreadsheetParser.MAX_SHARED_STRING_CHARACTERS / 4) + 1;
    byte[] content = rewrite(baseXlsx(), Map.of("xl/sharedStrings.xml", sharedStrings(4, length)));

    assertRejected(
        () -> SpreadsheetParser.parse(content, "a.xlsx", null), ErrorCode.IMPORT_LIMIT_EXCEEDED);
  }

  @Test
  void 한도_안의_엑셀은_그대로_읽는다() {
    List<List<Object>> rows = new ArrayList<>();
    rows.add(row("번호", "이름", "연락처", "메모"));
    for (int i = 0; i < 2_000; i++) {
      rows.add(row(i, "고객" + i, "010-0000-" + String.format("%04d", i), "메모 " + i));
    }
    byte[] content = xlsx(sheets("고객", rows, "두번째", List.of(row("a"), row("b"))));

    ParsedFile file = SpreadsheetParser.parse(content, "a.xlsx", "고객");

    ParsedSheet sheet = file.find("고객").orElseThrow();
    assertThat(sheet.rowCount()).isEqualTo(2_000);
    assertThat(sheet.rows().get(1_999).cells())
        .containsExactly("1999", "고객1999", "010-0000-1999", "메모 1999");
    assertThat(file.find("두번째")).isPresent();
  }
}
