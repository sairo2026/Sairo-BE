package com.sairo.be.domain.migration.service.parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.xssf.eventusermodel.ReadOnlySharedStringsTable;
import org.apache.poi.xssf.model.SharedStrings;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SpooledSharedStringsTest {

  private static final String HEAD =
      "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>";
  private static final String SPREAD = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
  private static final List<String> SHAPES =
      List.of(
          "<si><t>홍길동</t></si>",
          "<si><t>집 \uD83C\uDFE0 \uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
              + " \uD842\uDFB7</t></si>",
          "<si><t>첫 줄\n둘째 줄\r\n셋째&#10;넷째&#13;다섯째\t탭</t></si>",
          "<si><t xml:space=\"preserve\">  앞뒤 공백  </t></si>",
          "<si><t>  표시 없는 공백  </t></si>",
          "<si><r><rPr><b/></rPr><t>굵은 </t></r><r><t xml:space=\"preserve\"> 보통</t></r></si>",
          "<si><t>東京</t><rPh sb=\"0\" eb=\"2\"><t>トウキョウ</t></rPh><phoneticPr fontId=\"1\"/></si>",
          "<si><rPh sb=\"0\" eb=\"1\"><t>먼저 온 음</t></rPh><t>글자</t></si>",
          "<si><t>가나</t><phoneticPr fontId=\"1\" type=\"noConversion\"/></si>",
          "<si><t>앞_x000D_뒤_x000A__x005F_x000D__xD83D__xDE00_끝_x00</t></si>",
          "<si><t></t></si>",
          "<si><t/></si>",
          "<si/>",
          "<si>\n  <t>들여 쓴 것</t>\n</si>",
          "<si><t>&lt;a href=&quot;x&quot;&gt; &amp;amp; &#xAC00;</t></si>",
          "<si><t><![CDATA[<b>그대로</b>]]></t></si>",
          "<si><x:t xmlns:x=\"urn:other\">다른 이름공간</x:t><t>본문</t></si>",
          "<si><t>\u00A0\u3000\uFEFF특수 공백\u200B</t></si>");

  @TempDir private Path directory;

  private static String table(List<String> items) {
    return HEAD
        + "<sst xmlns=\""
        + SPREAD
        + "\" count=\""
        + items.size() * 3
        + "\" uniqueCount=\""
        + items.size()
        + "\">"
        + String.join("", items)
        + "</sst>";
  }

  private static byte[] book(List<List<String>> rows, String strings) throws IOException {
    StringBuilder sheet =
        new StringBuilder(HEAD).append("<worksheet xmlns=\"" + SPREAD + "\"><sheetData>");
    for (int row = 0; row < rows.size(); row++) {
      sheet.append("<row r=\"").append(row + 1).append("\">");
      for (int column = 0; column < rows.get(row).size(); column++) {
        sheet.append("<c r=\"").append((char) ('A' + column)).append(row + 1);
        sheet.append("\" t=\"s\"><v>").append(rows.get(row).get(column)).append("</v></c>");
      }
      sheet.append("</row>");
    }
    sheet.append("</sheetData></worksheet>");
    ByteArrayOutputStream base = new ByteArrayOutputStream();
    try (XSSFWorkbook workbook = new XSSFWorkbook()) {
      workbook.createSheet("S").createRow(0).createCell(0).setCellValue("x");
      workbook.write(base);
    }
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    try (var input = new ZipInputStream(new ByteArrayInputStream(base.toByteArray()));
        var zip = new ZipOutputStream(output)) {
      for (ZipEntry entry = input.getNextEntry(); entry != null; entry = input.getNextEntry()) {
        zip.putNextEntry(new ZipEntry(entry.getName()));
        if (entry.getName().equals("xl/sharedStrings.xml")) {
          zip.write(strings.getBytes(StandardCharsets.UTF_8));
        } else if (entry.getName().equals("xl/worksheets/sheet1.xml")) {
          zip.write(sheet.toString().getBytes(StandardCharsets.UTF_8));
        } else {
          input.transferTo(zip);
        }
        zip.closeEntry();
      }
    }
    return output.toByteArray();
  }

  private static class Rows implements SheetRows {
    private final List<List<String>> rows = new ArrayList<>();

    @Override
    public void start(String sheetName) {}

    @Override
    public void row(int rowNumber, List<String> cells) {
      rows.add(cells);
    }

    @Override
    public void end() {}
  }

  private static List<List<String>> cells(OPCPackage pkg, SharedStrings strings) throws Exception {
    Rows rows = new Rows();
    XlsxSheetReader.read(pkg, strings, rows, () -> {});
    return rows.rows;
  }

  private static List<String> randomItems(int count) {
    Random random = new Random(20270102);
    List<String> items = new ArrayList<>(SHAPES);
    for (int index = items.size(); index < count; index++) {
      int length =
          index % 997 == 0
              ? 32_760 + random.nextInt(16)
              : random.nextInt(index % 7 == 0 ? 300 : 12);
      StringBuilder text = new StringBuilder("<si><t xml:space=\"preserve\">");
      for (int letter = 0; letter < length; letter++) {
        switch (random.nextInt(8)) {
          case 0 -> text.append((char) ('a' + random.nextInt(26)));
          case 1 -> text.append(' ');
          case 2 -> text.appendCodePoint(0x1F300 + random.nextInt(200));
          default -> text.append((char) ('가' + random.nextInt(11_172)));
        }
      }
      items.add(text.append("</t></si>").toString());
    }
    return items;
  }

  @Test
  void 디스크에_둔_글자가_메모리에_둔_글자와_모두_같다() throws Exception {
    int count = 140_000;
    byte[] content = book(List.of(), table(randomItems(count)));
    try (OPCPackage pkg = OPCPackage.open(new ByteArrayInputStream(content));
        SpooledSharedStrings spooled = SpooledSharedStrings.read(pkg)) {
      ReadOnlySharedStringsTable kept = new ReadOnlySharedStringsTable(pkg);
      assertThat(spooled.getCount()).isEqualTo(kept.getCount());
      assertThat(spooled.getUniqueCount()).isEqualTo(kept.getUniqueCount()).isEqualTo(count);
      for (int item = 0; item < count; item++) {
        assertSame(spooled, kept, item);
      }
      Random random = new Random(3);
      for (int turn = 0; turn < 60_000; turn++) {
        assertSame(spooled, kept, random.nextInt(count));
      }
      assertSame(spooled, kept, 0);
      assertSame(spooled, kept, count - 1);
      for (int missing : new int[] {count, count + 1, Integer.MAX_VALUE}) {
        assertThatThrownBy(() -> kept.getItemAt(missing)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> spooled.getItemAt(missing))
            .isInstanceOf(IllegalStateException.class);
      }
      for (int negative : new int[] {-1, -4_096, -8_192, Integer.MIN_VALUE}) {
        assertThatThrownBy(() -> kept.getItemAt(negative))
            .isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> spooled.getItemAt(negative))
            .isInstanceOf(IndexOutOfBoundsException.class);
      }
    }
  }

  private static void assertSame(SharedStrings spooled, SharedStrings kept, int item) {
    String expected = kept.getItemAt(item).toString();
    if (!expected.equals(spooled.getItemAt(item).toString())) {
      assertThat(spooled.getItemAt(item).toString()).as("번호 %d", item).isEqualTo(expected);
    }
  }

  @Test
  void 두_방식으로_읽은_모든_칸이_같다() throws Exception {
    List<String> items = randomItems(3_000);
    Random random = new Random(5);
    List<List<String>> rows = new ArrayList<>();
    for (int first = 0; first < items.size(); first += 6) {
      List<String> row = new ArrayList<>();
      for (int column = 0; column < 6; column++) {
        row.add(String.valueOf(first + column));
        row.add(String.valueOf(random.nextInt(items.size())));
      }
      rows.add(row);
    }
    byte[] content = book(rows, table(items));
    Path file = Files.write(directory.resolve("same.xlsx"), content);
    Rows streamed = new Rows();
    SpreadsheetParser.stream(file, "same.xlsx", streamed);
    try (OPCPackage pkg = OPCPackage.open(new ByteArrayInputStream(content));
        SpooledSharedStrings spooled = SpooledSharedStrings.read(pkg)) {
      List<List<String>> expected = cells(pkg, new ReadOnlySharedStringsTable(pkg));

      assertThat(expected).hasSize(500).allMatch(row -> row.size() == 12);
      assertThat(cells(pkg, spooled)).isEqualTo(expected);
      assertThat(streamed.rows).isEqualTo(expected);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"3", "-1", "-4096", "2147483648", "가", ""})
  void 없는_번호를_가리키는_칸은_두_방식이_같게_끝난다(String index) throws Exception {
    byte[] content = book(List.of(List.of("0", index)), table(SHAPES.subList(0, 3)));
    Path file = Files.write(directory.resolve("missing.xlsx"), content);

    assertThat(outcome(rows -> SpreadsheetParser.stream(file, "a.xlsx", rows)))
        .isEqualTo(
            outcome(
                rows -> {
                  try (OPCPackage pkg = OPCPackage.open(new ByteArrayInputStream(content))) {
                    XlsxSheetReader.read(pkg, new ReadOnlySharedStringsTable(pkg), rows, () -> {});
                  }
                }));
  }

  private interface Reading {
    void into(Rows rows) throws Exception;
  }

  private static String outcome(Reading reading) {
    Rows rows = new Rows();
    try {
      reading.into(rows);
      return rows.rows.toString();
    } catch (Exception failure) {
      return "거절";
    }
  }

  @Test
  void 공유_문자열이_없거나_비어_있어도_읽는다() throws Exception {
    byte[] empty = book(List.of(), "");
    byte[] none = book(List.of(), table(List.of()));
    for (byte[] content : List.of(empty, none)) {
      try (OPCPackage pkg = OPCPackage.open(new ByteArrayInputStream(content));
          SpooledSharedStrings spooled = SpooledSharedStrings.read(pkg)) {
        assertThat(spooled.getUniqueCount()).isZero();
        assertThatThrownBy(() -> spooled.getItemAt(0)).isInstanceOf(IllegalStateException.class);
      }
    }
  }

  private static byte[] withoutStrings(byte[] book) throws IOException {
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    try (var input = new ZipInputStream(new ByteArrayInputStream(book));
        var zip = new ZipOutputStream(output)) {
      for (ZipEntry entry = input.getNextEntry(); entry != null; entry = input.getNextEntry()) {
        String name = entry.getName();
        if (name.equals("xl/sharedStrings.xml")) {
          continue;
        }
        String content = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        String kept =
            content
                .replaceAll("<Override[^>]*sharedStrings[^>]*/>", "")
                .replaceAll("<Relationship [^>]*sharedStrings[^>]*/>", "")
                .replaceAll(
                    "<sheetData>.*</sheetData>",
                    "<sheetData><row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>고객번호</t></is></c>"
                        + "<c r=\"B1\" t=\"str\"><v>성명</v></c></row><row r=\"2\"><c r=\"A2\">"
                        + "<v>12.5</v></c><c r=\"B2\" t=\"inlineStr\"><is><t>가람</t></is></c></row>"
                        + "</sheetData>");
        assertThat(kept).doesNotContain("sharedStrings");
        zip.putNextEntry(new ZipEntry(name));
        zip.write(kept.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
      }
    }
    return output.toByteArray();
  }

  @Test
  void 공유_문자열_파일이_아예_없는_엑셀도_두_방식이_같게_읽는다() throws Exception {
    byte[] content = withoutStrings(book(List.of(List.of("0")), table(SHAPES.subList(0, 1))));
    Path file = Files.write(directory.resolve("inline.xlsx"), content);
    Rows streamed = new Rows();
    Rows kept = new Rows();

    SpreadsheetParser.stream(file, "inline.xlsx", streamed);
    XlsxSheetReader.read(content, kept);

    assertThat(streamed.rows)
        .isEqualTo(kept.rows)
        .containsExactly(List.of("고객번호", "성명"), List.of("12.5", "가람"));
  }

  @Test
  void 글자_하나가_지나치게_길면_거절한다() throws Exception {
    String longest = "가".repeat(SpooledSharedStrings.MAX_ITEM_CHARACTERS + 1);
    Path file = directory.resolve("long.xlsx");
    try (OutputStream output = Files.newOutputStream(file)) {
      output.write(book(List.of(), table(List.of("<si><t>" + longest + "</t></si>"))));
    }

    assertThatThrownBy(() -> SpreadsheetParser.stream(file, "long.xlsx", new Rows()))
        .isInstanceOfSatisfying(
            BusinessException.class,
            failure ->
                assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.IMPORT_LIMIT_EXCEEDED));
  }

  @Test
  void 성공하든_실패하든_멈추든_임시_파일이_남지_않는다() throws Exception {
    byte[] good = book(List.of(List.of("0", "1")), table(SHAPES.subList(0, 3)));
    byte[] broken = book(List.of(List.of("9")), table(SHAPES.subList(0, 3)));
    byte[] cut = book(List.of(List.of("0")), HEAD + "<sst xmlns=\"" + SPREAD + "\"><si><t>가");
    Path file = directory.resolve("temp.xlsx");

    Files.write(file, good);
    SpreadsheetParser.stream(file, "a.xlsx", new Rows());
    assertThat(leftovers()).isEmpty();
    IllegalStateException stop = new IllegalStateException();
    assertThatThrownBy(
            () ->
                SpreadsheetParser.stream(
                    file,
                    "a.xlsx",
                    new Rows() {
                      @Override
                      public void row(int rowNumber, List<String> cells) {
                        throw stop;
                      }
                    }))
        .isSameAs(stop);
    assertThat(leftovers()).isEmpty();
    for (byte[] content : List.of(broken, cut)) {
      Files.write(file, content);
      assertThatThrownBy(() -> SpreadsheetParser.stream(file, "a.xlsx", new Rows()))
          .isInstanceOf(BusinessException.class);
      assertThat(leftovers()).isEmpty();
    }
  }

  private static List<Path> leftovers() throws IOException {
    String prefix = "sairo-import-" + ProcessHandle.current().pid() + "-";
    try (Stream<Path> files = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
      return files
          .filter(file -> file.getFileName().toString().startsWith(prefix))
          .filter(file -> file.getFileName().toString().endsWith(".strings"))
          .toList();
    }
  }
}
