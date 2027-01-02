package com.sairo.be.domain.migration.service.parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFClientAnchor;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class XlsxArchiveTest {

  private static final int MIB = 1024 * 1024;
  private static final String HEAD =
      "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>";
  private static final String SPREAD = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
  private static final String OFFICE =
      "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
  private static final String PACKAGED = "http://schemas.openxmlformats.org/package/2006/";
  private static final String TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.";

  @TempDir private Path directory;

  private interface Content {
    void write(OutputStream output) throws IOException;
  }

  private static final class Book {
    private String stylesPath = "xl/styles.xml";
    private final List<String> sheetPaths = new ArrayList<>(List.of("xl/worksheets/sheet1.xml"));
    private final Map<String, Content> parts = new LinkedHashMap<>();

    private Book part(String name, Content content) {
      parts.put(name, content);
      return this;
    }
  }

  private static Content text(String value) {
    return output -> output.write(value.getBytes(StandardCharsets.UTF_8));
  }

  private static Content filled(long bytes) {
    return output -> {
      byte[] chunk = new byte[64 * 1024];
      for (long left = bytes; left > 0; left -= chunk.length) {
        output.write(chunk, 0, (int) Math.min(chunk.length, left));
      }
    };
  }

  private static Content sheet(int rows, int padding) {
    return output -> {
      output.write(
          (HEAD + "<worksheet xmlns=\"" + SPREAD + "\"><sheetData>")
              .getBytes(StandardCharsets.UTF_8));
      String blank = " ".repeat(padding);
      for (int row = 1; row <= rows; row++) {
        output.write(
            ("<row r=\""
                    + row
                    + "\"><c r=\"A"
                    + row
                    + "\" t=\"inlineStr\"><is><t>값"
                    + row * 7919L
                    + "</t></is></c></row>"
                    + blank)
                .getBytes(StandardCharsets.UTF_8));
      }
      output.write("</sheetData></worksheet>".getBytes(StandardCharsets.UTF_8));
    };
  }

  private Path write(Book book) throws IOException {
    Map<String, Content> parts = new LinkedHashMap<>();
    StringBuilder types =
        new StringBuilder(HEAD)
            .append("<Types xmlns=\"")
            .append(PACKAGED)
            .append("content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd")
            .append(".openxmlformats-package.relationships+xml\"/><Default Extension=\"jpeg\"")
            .append(" ContentType=\"image/jpeg\"/><Default Extension=\"bin\" ContentType=\"")
            .append("application/octet-stream\"/>")
            .append(override("xl/workbook.xml", "sheet.main+xml"))
            .append(override(book.stylesPath, "styles+xml"));
    StringBuilder relations =
        new StringBuilder(HEAD)
            .append("<Relationships xmlns=\"")
            .append(PACKAGED)
            .append("relationships\"><Relationship Id=\"s\" Type=\"")
            .append(OFFICE)
            .append("/styles\" Target=\"/")
            .append(book.stylesPath)
            .append("\"/>");
    StringBuilder sheets = new StringBuilder();
    for (int index = 0; index < book.sheetPaths.size(); index++) {
      String path = book.sheetPaths.get(index);
      if (book.sheetPaths.indexOf(path) == index) {
        types.append(override(path, "worksheet+xml"));
      }
      relations.append("<Relationship Id=\"r").append(index).append("\" Type=\"").append(OFFICE);
      relations.append("/worksheet\" Target=\"/").append(path).append("\"/>");
      sheets.append("<sheet name=\"S").append(index).append("\" sheetId=\"").append(index + 1);
      sheets.append("\" r:id=\"r").append(index).append("\"/>");
      parts.put(path, sheet(3, 0));
    }
    parts.put("[Content_Types].xml", text(types + "</Types>"));
    parts.put(
        "_rels/.rels",
        text(
            HEAD
                + "<Relationships xmlns=\""
                + PACKAGED
                + "relationships\"><Relationship Id=\"w\" Type=\""
                + OFFICE
                + "/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>"));
    parts.put("xl/_rels/workbook.xml.rels", text(relations + "</Relationships>"));
    parts.put(
        "xl/workbook.xml",
        text(
            HEAD
                + "<workbook xmlns=\""
                + SPREAD
                + "\" xmlns:r=\""
                + OFFICE
                + "\"><sheets>"
                + sheets
                + "</sheets></workbook>"));
    parts.put(book.stylesPath, text(HEAD + "<styleSheet xmlns=\"" + SPREAD + "\"/>"));
    parts.putAll(book.parts);
    Path file = Files.createTempFile(directory, "book", ".xlsx");
    try (var zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
      zip.setLevel(Deflater.BEST_SPEED);
      for (Map.Entry<String, Content> part : parts.entrySet()) {
        zip.putNextEntry(new ZipEntry(part.getKey()));
        part.getValue().write(zip);
        zip.closeEntry();
      }
    }
    return file;
  }

  private static String override(String path, String type) {
    return "<Override PartName=\"/" + path + "\" ContentType=\"" + TYPE + type + "\"/>";
  }

  private static final class Counter implements SheetRows {
    private final List<String> first = new ArrayList<>();
    private int sheets;
    private int rows;

    @Override
    public void start(String sheetName) {
      sheets++;
    }

    @Override
    public void row(int rowNumber, List<String> cells) {
      if (rows++ == 0) {
        first.addAll(cells);
      }
    }

    @Override
    public void end() {}
  }

  private static Counter read(Path file) {
    Counter counter = new Counter();
    SpreadsheetParser.stream(file, "매물.xlsx", counter);
    return counter;
  }

  private static void assertRejected(Path file, ErrorCode expected) {
    assertThatThrownBy(() -> read(file))
        .isInstanceOfSatisfying(
            BusinessException.class,
            failure -> assertThat(failure.getErrorCode()).isEqualTo(expected));
  }

  @Test
  void 사진은_크기와_개수에서_빼고_시트만_읽는다() throws Exception {
    Book book = new Book().part("xl/media/album.jpeg", filled(130L * MIB));
    for (int picture = 0; picture < 1_500; picture++) {
      book.part("xl/media/image" + picture + ".jpeg", filled(10));
    }

    Counter counter = read(write(book));

    assertThat(counter.rows).isEqualTo(3);
    assertThat(counter.first).containsExactly("값7919");
  }

  @Test
  void 사진을_뺀_항목은_1000개까지이고_사진까지는_20000개까지다() throws Exception {
    Book others = new Book();
    for (int index = 0; index < SpreadsheetParser.MAX_ZIP_ENTRIES; index++) {
      others.part("xl/drawings/drawing" + index + ".xml", text("<a/>"));
    }
    assertRejected(write(others), ErrorCode.IMPORT_LIMIT_EXCEEDED);

    Book pictures = new Book();
    for (int index = 0; index < XlsxArchive.MAX_ENTRIES; index++) {
      pictures.part("xl/media/image" + index + ".jpeg", filled(1));
    }
    assertRejected(write(pictures), ErrorCode.IMPORT_LIMIT_EXCEEDED);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "XL/MEDIA/image1.jpeg",
        "xl/media\\image1.jpeg",
        "xl/media/../image1.jpeg",
        "xl/media/more/image1.jpeg",
        "/xl/media/image1.jpeg",
        "./xl/media/image1.jpeg",
        "xl/media2/image1.jpeg"
      })
  void 사진_이름을_흉내_낸_항목은_크기를_센다(String name) throws Exception {
    assertRejected(
        write(new Book().part(name, filled(SpreadsheetParser.MAX_ZIP_ENTRY_BYTES + 1))),
        ErrorCode.IMPORT_LIMIT_EXCEEDED);
  }

  @Test
  void 사진_자리에_둔_시트와_서식은_읽지_않는다() throws Exception {
    Book sheet = new Book();
    sheet.sheetPaths.set(0, "xl/media/sheet1.xml");
    assertRejected(write(sheet), ErrorCode.UNSUPPORTED_FILE_TYPE);

    Book styles = new Book();
    styles.stylesPath = "xl/media/styles.xml";
    Counter counter = new Counter();
    Path file = write(styles);
    try {
      SpreadsheetParser.stream(file, "매물.xlsx", counter);
    } catch (BusinessException failure) {
      assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.UNSUPPORTED_FILE_TYPE);
      assertThat(counter.rows).isZero();
    }
  }

  @Test
  void 역슬래시로_적은_사진도_읽지_않는다() throws Exception {
    Book picture = new Book().part("xl\\media\\album.jpeg", filled(70L * MIB));
    assertThat(read(write(picture)).rows).isEqualTo(3);

    Book sheet = new Book();
    sheet.sheetPaths.set(0, "xl/media/sheet1.xml");
    sheet.part("xl\\media\\sheet2.xml", sheet(3, 0));
    assertRejected(write(sheet), ErrorCode.UNSUPPORTED_FILE_TYPE);
  }

  @Test
  void 시트_자리에_둔_서식은_거절한다() throws Exception {
    Book styles = new Book();
    styles.stylesPath = "xl/worksheets/styles.xml";

    assertRejected(write(styles), ErrorCode.UNSUPPORTED_FILE_TYPE);
  }

  @Test
  void 같은_시트를_여러_번_가리키면_읽은_양을_모두_더해_한도를_본다() throws Exception {
    Book twice = new Book();
    twice.sheetPaths.add("xl/worksheets/sheet1.xml");
    twice.part("xl/worksheets/sheet1.xml", sheet(20_000, 0));
    Path file = write(twice);
    assertThat(read(file).rows).isEqualTo(40_000);

    byte[] buffer = new byte[8192];
    try (XlsxArchive archive = XlsxArchive.open(file, () -> {}, 2L * MIB)) {
      var entry = archive.getEntry("xl/worksheets/sheet1.xml");
      archive.startSheets();
      try (var first = archive.getInputStream(entry)) {
        assertThat(first.transferTo(OutputStream.nullOutputStream())).isBetween(MIB + 1L, 2L * MIB);
      }
      try (var second = archive.getInputStream(entry)) {
        assertThatThrownBy(
                () -> {
                  while (second.read(buffer) >= 0) {
                    continue;
                  }
                })
            .isInstanceOf(BusinessException.class);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"xl/sheets/data.xml", "xl/Worksheets/Sheet1.xml", "xl/worksheets/old/sheet.xml"})
  void 표준과_다른_자리의_시트도_읽는다(String path) throws Exception {
    Book book = new Book();
    book.sheetPaths.set(0, path);

    assertThat(read(write(book)).rows).isEqualTo(3);
  }

  @Test
  void 그림을_붙인_통합_문서도_줄을_모두_읽는다() throws Exception {
    Path file = directory.resolve("drawing.xlsx");
    try (XSSFWorkbook workbook = new XSSFWorkbook();
        OutputStream output = Files.newOutputStream(file)) {
      var sheet = workbook.createSheet("매물");
      for (int row = 0; row < 5; row++) {
        sheet.createRow(row).createCell(0).setCellValue("매물" + row);
      }
      int picture = workbook.addPicture(new byte[] {1, 2, 3}, Workbook.PICTURE_TYPE_JPEG);
      sheet.createDrawingPatriarch().createPicture(new XSSFClientAnchor(), picture);
      workbook.write(output);
    }

    Counter counter = read(file);

    assertThat(counter.rows).isEqualTo(5);
    assertThat(counter.first).containsExactly("매물0");
  }

  @Test
  void 푼_크기가_64MB를_넘는_시트도_끝까지_읽는다() throws Exception {
    int rows = 300_000;

    Counter counter = read(write(new Book().part("xl/worksheets/sheet1.xml", sheet(rows, 160))));

    assertThat(counter.rows).isEqualTo(rows);
  }

  @Test
  void 시트가_아닌_항목은_64MB까지이고_지나치게_눌린_시트는_거절한다() throws Exception {
    assertRejected(
        write(new Book().part("xl/styles.xml", filled(SpreadsheetParser.MAX_ZIP_ENTRY_BYTES + 1))),
        ErrorCode.IMPORT_LIMIT_EXCEEDED);
    assertRejected(
        write(new Book().part("xl/worksheets/sheet1.xml", sheet(20, 4 * MIB))),
        ErrorCode.IMPORT_LIMIT_EXCEEDED);
  }

  @Test
  void 읽는_동안_진행을_알리고_멈추라면_그대로_멈춘다() throws Exception {
    Path file = write(new Book().part("xl/worksheets/sheet1.xml", sheet(50_000, 0)));
    AtomicInteger told = new AtomicInteger();
    Counter counter = new Counter();

    SpreadsheetParser.stream(file, "매물.xlsx", counter, told::incrementAndGet);

    assertThat(told.get()).isGreaterThan(300);
    IllegalStateException stop = new IllegalStateException();
    int half = told.get() * 3 / 4;
    told.set(0);
    Counter stopped = new Counter();
    assertThatThrownBy(
            () ->
                SpreadsheetParser.stream(
                    file,
                    "매물.xlsx",
                    stopped,
                    () -> {
                      if (told.incrementAndGet() > half) {
                        throw stop;
                      }
                    }))
        .isSameAs(stop);
    assertThat(stopped.rows).isBetween(1, 49_999);
  }
}
