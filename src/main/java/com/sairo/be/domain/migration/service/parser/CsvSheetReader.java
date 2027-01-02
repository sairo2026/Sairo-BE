package com.sairo.be.domain.migration.service.parser;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

final class CsvSheetReader {

  static final String SHEET_NAME = "Sheet1";
  private static final int BOM_BYTES = 3;

  private CsvSheetReader() {}

  private static final long MAX_RECORD_CHARACTERS =
      (long) SpreadsheetParser.MAX_COLUMNS * (SpreadsheetParser.MAX_CELL_CHARACTERS + 4L);

  static void read(byte[] content, SheetRows rows) throws IOException {
    String text = decode(content);
    read(new StringReader(text), detectDelimiter(text), rows, () -> {});
  }

  static void read(Path file, SheetRows rows) throws IOException {
    Charset charset = charsetOf(file);
    char delimiter;
    try (Reader reader = bounded(file, charset)) {
      delimiter = detectDelimiter(firstLine(reader));
    }
    try (RecordBoundedReader reader = bounded(file, charset)) {
      read(reader, delimiter, rows, reader::recordRead);
    }
  }

  private static void read(Reader text, char delimiter, SheetRows rows, Runnable afterRecord)
      throws IOException {
    CSVFormat format =
        CSVFormat.DEFAULT
            .builder()
            .setDelimiter(delimiter)
            .setIgnoreEmptyLines(false)
            .setTrim(false)
            .get();
    rows.start(SHEET_NAME);
    try (CSVParser parser = format.parse(text)) {
      for (CSVRecord record : parser) {
        List<String> cells = new ArrayList<>(record.size());
        for (String value : record) {
          cells.add(withoutFormulaGuard(value));
        }
        rows.row((int) record.getRecordNumber(), cells);
        afterRecord.run();
      }
    }
    rows.end();
  }

  static String guarded(String value) {
    return value.equals(withoutFormulaGuard(value)) ? value : "'" + value;
  }

  private static RecordBoundedReader bounded(Path file, Charset charset) throws IOException {
    return bounded(SpreadsheetTempFile.input(file), charset);
  }

  static RecordBoundedReader bounded(InputStream file, Charset charset) throws IOException {
    InputStream input = new BufferedInputStream(file);
    try {
      if (charset.equals(StandardCharsets.UTF_8)) {
        input.mark(BOM_BYTES);
        byte[] head = input.readNBytes(BOM_BYTES);
        if (!hasBom(head)) {
          input.reset();
        }
      }
      return new RecordBoundedReader(
          new InputStreamReader(input, strictDecoder(charset)), MAX_RECORD_CHARACTERS);
    } catch (IOException | RuntimeException failure) {
      SpreadsheetTempFile.closeAfter(failure, input);
      throw failure;
    }
  }

  private static Charset charsetOf(Path file) throws IOException {
    CharacterCodingException failure = null;
    boolean marked;
    try (InputStream input = SpreadsheetTempFile.input(file)) {
      marked = hasBom(input.readNBytes(BOM_BYTES));
    }
    for (String name : marked ? List.of("UTF-8") : List.of("UTF-8", "x-windows-949", "EUC-KR")) {
      if (!Charset.isSupported(name)) {
        continue;
      }
      Charset charset = Charset.forName(name);
      char[] buffer = new char[8192];
      try (RecordBoundedReader reader = bounded(file, charset)) {
        while (reader.read(buffer, 0, buffer.length) >= 0) {
          reader.recordRead();
        }
        return charset;
      } catch (CharacterCodingException e) {
        if (failure == null) {
          failure = e;
        }
      }
    }
    throw failure == null ? new CharacterCodingException() : failure;
  }

  private static String firstLine(Reader reader) throws IOException {
    StringBuilder line = new StringBuilder();
    for (int value = reader.read(); value >= 0 && value != '\n'; value = reader.read()) {
      line.append((char) value);
    }
    return line.toString();
  }

  private static boolean hasBom(byte[] content) {
    return content.length >= BOM_BYTES
        && (content[0] & 0xFF) == 0xEF
        && (content[1] & 0xFF) == 0xBB
        && (content[2] & 0xFF) == 0xBF;
  }

  private static final String FORMULA_CHARS = "=+-@\uFF1D\uFF0B\uFF0D\uFF20";

  private static String withoutFormulaGuard(String value) {
    if (value == null || value.length() < 2 || value.charAt(0) != '\'') {
      return value;
    }
    String rest = value.substring(1);
    if (startsLikeFormula(rest)
        || (rest.charAt(0) == '\'' && startsLikeFormula(rest.substring(1)))) {
      return rest;
    }
    return value;
  }

  private static boolean startsLikeFormula(String text) {
    if (text.isEmpty()) {
      return false;
    }
    char first = text.charAt(0);
    if (first == '\t' || first == '\r') {
      return true;
    }
    for (int index = 0; index < text.length(); index++) {
      char ch = text.charAt(index);
      if (Character.isWhitespace(ch) || Character.isSpaceChar(ch)) {
        continue;
      }
      return FORMULA_CHARS.indexOf(ch) >= 0;
    }
    return false;
  }

  private static String decode(byte[] content) throws CharacterCodingException {
    int offset = hasBom(content) ? BOM_BYTES : 0;
    try {
      return strictDecode(content, offset, StandardCharsets.UTF_8);
    } catch (CharacterCodingException e) {
      if (offset == 0) {
        for (String name : List.of("x-windows-949", "EUC-KR")) {
          if (Charset.isSupported(name)) {
            try {
              return strictDecode(content, 0, Charset.forName(name));
            } catch (CharacterCodingException ignored) {
              // 다음 지원 인코딩에서도 원본 바이트 전부가 유효해야 한다.
            }
          }
        }
      }
      throw e;
    }
  }

  private static String strictDecode(byte[] content, int offset, Charset charset)
      throws CharacterCodingException {
    return strictDecoder(charset)
        .decode(ByteBuffer.wrap(content, offset, content.length - offset))
        .toString();
  }

  private static CharsetDecoder strictDecoder(Charset charset) {
    return charset
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT);
  }

  private static char detectDelimiter(String text) {
    int end = text.indexOf('\n');
    String first = end < 0 ? text : text.substring(0, end);
    char best = ',';
    int bestCount = count(first, ',');
    for (char candidate : new char[] {'\t', ';'}) {
      int count = count(first, candidate);
      if (count > bestCount) {
        best = candidate;
        bestCount = count;
      }
    }
    return best;
  }

  private static int count(String text, char target) {
    boolean quoted = false;
    int count = 0;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '"') {
        quoted = !quoted;
      } else if (c == target && !quoted) {
        count++;
      }
    }
    return count;
  }
}
