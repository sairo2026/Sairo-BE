package com.sairo.be.domain.migration.service.parser;

import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

final class CsvSheetReader {

  static final String SHEET_NAME = "Sheet1";

  private CsvSheetReader() {}

  static void read(byte[] content, SheetCollector collector) throws IOException {
    String text = decode(content);
    CSVFormat format =
        CSVFormat.DEFAULT
            .builder()
            .setDelimiter(detectDelimiter(text))
            .setIgnoreEmptyLines(false)
            .setTrim(false)
            .get();
    SheetAccumulator accumulator = collector.start(SHEET_NAME);
    try (CSVParser parser = format.parse(new StringReader(text))) {
      for (CSVRecord record : parser) {
        List<String> cells = new ArrayList<>(record.size());
        for (String value : record) {
          cells.add(withoutFormulaGuard(value));
        }
        accumulator.addRow((int) record.getRecordNumber(), cells);
      }
    }
    collector.finish(accumulator);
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
    int offset = 0;
    if (content.length >= 3
        && (content[0] & 0xFF) == 0xEF
        && (content[1] & 0xFF) == 0xBB
        && (content[2] & 0xFF) == 0xBF) {
      offset = 3;
    }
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
    return charset
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(content, offset, content.length - offset))
        .toString();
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
