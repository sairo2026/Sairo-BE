package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.migration.service.ImportPieceWriter.Piece;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.domain.migration.service.parser.ParsedSheet;
import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ImportPieceWriterTest {

  @TempDir private Path directory;

  @Test
  void xls_시트별_문자와_날짜와_불리언과_수식_캐시는_일반_경로와_일치한다() throws IOException {
    byte[] bytes;
    try (var book = new org.apache.poi.hssf.usermodel.HSSFWorkbook();
        var output = new java.io.ByteArrayOutputStream()) {
      book.createSheet("비어 있음");
      var sheet = book.createSheet("고객");
      var header = sheet.createRow(0);
      for (int i = 0; i < 8; i++) header.createCell(i).setCellValue("항목" + i);
      var row = sheet.createRow(3);
      row.createCell(0).setCellValue("0010");
      row.createCell(1).setCellValue("가상 고객");
      row.createCell(2).setCellValue(true);
      var style = book.createCellStyle();
      style.setDataFormat(book.createDataFormat().getFormat("yyyy-mm-dd"));
      row.createCell(3).setCellValue(45512);
      row.getCell(3).setCellStyle(style);
      row.createCell(5).setCellValue(123.45);
      row.createCell(6).setCellFormula("1+2");
      row.createCell(7).setCellFormula("A4&B4");
      book.getCreationHelper().createFormulaEvaluator().evaluateAll();
      book.write(output);
      bytes = output.toByteArray();
    }
    var pieces = split("파일.XLS", bytes);
    assertThat(pieces).hasSize(1);
    assertThat(pieces.getFirst().firstRow()).isEqualTo(4);
    assertThat(cells(read(pieces.getFirst().bytes(), "조각.csv", "Sheet1")))
        .isEqualTo(cells(read(bytes, "파일.xls", "고객")));
  }

  @Test
  void xls_사백만_바이트가_넘어도_한_파일에서_원본_행을_지킨다() throws IOException {
    byte[] bytes;
    try (var book = new org.apache.poi.hssf.usermodel.HSSFWorkbook();
        var output = new java.io.ByteArrayOutputStream()) {
      var sheet = book.createSheet("고객");
      sheet.createRow(0).createCell(0).setCellValue("번호");
      for (int i = 1; i <= 10001; i++)
        sheet.createRow(i).createCell(0).setCellValue("0".repeat(415) + i);
      book.write(output);
      bytes = output.toByteArray();
    }
    assertThat(bytes.length).isGreaterThan(4000000);
    var pieces = split("자료.xls", bytes);
    assertThat(pieces).hasSizeGreaterThan(1);
    assertThat(pieces.stream().mapToInt(Piece::rowCount).sum()).isEqualTo(10001);
    assertThat(pieces.getFirst().firstRow()).isEqualTo(2);
    assertThat(pieces.getLast().lastRow()).isEqualTo(10002);
  }

  private List<Piece> split(String fileName, byte[] content) throws IOException {
    Path file = Files.write(directory.resolve("source"), content);
    List<Piece> pieces = new ArrayList<>();
    SpreadsheetParser.stream(file, fileName, new ImportPieceWriter(null, 1_000_000, pieces::add));
    return pieces;
  }

  private static ParsedSheet read(byte[] content, String fileName, String sheet) {
    return SpreadsheetParser.parse(content, fileName, sheet).find(sheet).orElseThrow();
  }

  private static List<List<String>> cells(ParsedSheet sheet) {
    return sheet.rows().stream().map(ParsedRow::cells).toList();
  }

  @Test
  void 만_줄마다_나누고_머리글과_빈_줄_뒤의_원본_줄_번호를_지킨다() throws IOException {
    StringBuilder text = new StringBuilder("번호;이름\n");
    for (int index = 1; index <= 20_001; index++) {
      text.append(index).append(";\"가람;").append(index).append("\"\n");
      if (index == 10_000) {
        text.append(";\n");
      }
    }

    List<Piece> pieces = split("자료.csv", text.toString().getBytes(StandardCharsets.UTF_8));

    assertThat(pieces).extracting(Piece::rowCount).containsExactly(10_000, 10_000, 1);
    assertThat(pieces).extracting(Piece::firstRow).containsExactly(2, 10_003, 20_003);
    assertThat(pieces).extracting(Piece::lastRow).containsExactly(10_001, 20_002, 20_003);
    ParsedSheet last = read(pieces.get(2).bytes(), "조각.csv", "Sheet1");
    assertThat(last.headers()).containsExactly("번호", "이름");
    assertThat(cells(last)).containsExactly(List.of("20001", "가람;20001"));
    assertThat(ImportUploadSplitter.pieceName("자료.csv", pieces.get(1)))
        .isEqualTo("자료 10003-20002행.csv");
  }

  @Test
  void 나눈_파일은_원본을_그대로_읽은_값과_같다() throws IOException {
    String text = "이름,메모,금액,번호\n\"가, 람\",\"두 줄\n메모\",'=1+1,007\n나래,,\"따옴표 \"\"안\"\"\",-5\n";
    for (Charset charset : List.of(StandardCharsets.UTF_8, Charset.forName("x-windows-949"))) {
      byte[] content = text.getBytes(charset);
      List<Piece> pieces = split("자료.csv", content);
      assertThat(pieces).hasSize(1);
      assertThat(cells(read(pieces.get(0).bytes(), "조각.csv", "Sheet1")))
          .isEqualTo(cells(read(content, "자료.csv", "Sheet1")));
    }
  }

  @Test
  void 엑셀은_시트마다_나누고_줄이_없는_시트는_만들지_않는다() throws IOException {
    byte[] content;
    try (XSSFWorkbook workbook = new XSSFWorkbook();
        var output = new java.io.ByteArrayOutputStream()) {
      for (String name : List.of("고객", "빈 시트", "추가")) {
        var sheet = workbook.createSheet(name);
        sheet.createRow(0).createCell(0).setCellValue("이름");
        if (!name.equals("빈 시트")) {
          sheet.createRow(1).createCell(0).setCellValue("'=" + name);
        }
      }
      workbook.write((OutputStream) output);
      content = output.toByteArray();
    }

    List<Piece> pieces = split("자료.xlsx", content);

    assertThat(pieces).extracting(Piece::sheetName).containsExactly("고객", "추가");
    assertThat(cells(read(pieces.get(0).bytes(), "조각.csv", "Sheet1")))
        .isEqualTo(cells(read(content, "자료.xlsx", "고객")));
    assertThat(ImportUploadSplitter.pieceName("자료.xlsx", pieces.get(1)))
        .isEqualTo("자료 추가 2-2행.csv");
  }

  @Test
  void 시트가_쉰_개를_넘으면_큰_파일도_받지_않는다() throws IOException {
    byte[] content;
    try (XSSFWorkbook workbook = new XSSFWorkbook();
        var output = new java.io.ByteArrayOutputStream()) {
      for (int index = 0; index <= SpreadsheetParser.MAX_SHEETS; index++) {
        workbook.createSheet("시트" + index).createRow(0).createCell(0).setCellValue("이름");
      }
      workbook.write((OutputStream) output);
      content = output.toByteArray();
    }

    assertThatThrownBy(() -> split("자료.xlsx", content))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.IMPORT_LIMIT_EXCEEDED));
  }

  @Test
  void 닫히지_않은_따옴표는_메모리에_다_담지_않고_거절한다() {
    byte[] content = ("이름,메모\n가람,\"" + "가".repeat(4_000_000)).getBytes(StandardCharsets.UTF_8);
    assertThatThrownBy(() -> split("자료.csv", content))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.IMPORT_LIMIT_EXCEEDED));
  }

  @Test
  void 받는_쪽에서_난_오류는_파일_형식_오류로_바뀌지_않는다() throws IOException {
    Path file = Files.writeString(directory.resolve("source"), "이름\n가람\n");
    assertThatThrownBy(
            () ->
                SpreadsheetParser.stream(
                    file,
                    "자료.csv",
                    new ImportPieceWriter(
                        null,
                        1_000_000,
                        piece -> {
                          throw new IllegalStateException("저장 실패");
                        })))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void 정한_줄_수까지_받고_한_줄이라도_넘으면_거절한다() throws IOException {
    Path file = Files.writeString(directory.resolve("limited"), "이름\n가람\n나래\n다온\n");
    List<ImportPieceWriter.Piece> pieces = new ArrayList<>();
    SpreadsheetParser.stream(file, "자료.csv", new ImportPieceWriter(null, 3, pieces::add));
    assertThat(pieces).singleElement().extracting(ImportPieceWriter.Piece::rowCount).isEqualTo(3);
    assertThatThrownBy(
            () ->
                SpreadsheetParser.stream(
                    file, "자료.csv", new ImportPieceWriter(null, 2, piece -> {})))
        .isInstanceOfSatisfying(
            BusinessException.class,
            limited ->
                assertThat(limited.getErrorCode()).isEqualTo(ErrorCode.IMPORT_LIMIT_EXCEEDED));
  }
}
