package com.sairo.be.domain.migration.service.parser;

import java.util.List;

public final class ExportedFailureHeader {

  public static final String FIRST = "원본 행 번호";
  public static final String REASON = "실패 원인";
  public static final String FIX = "고치는 방법";

  private static final int HELPER_COLUMNS = 3;
  private static final int NAME_MAX_LENGTH = 30;

  private ExportedFailureHeader() {}

  public static boolean matches(List<String> headers, int size) {
    if (headers == null || size < HELPER_COLUMNS || size > headers.size()) {
      return false;
    }
    String first = headers.get(0);
    return first != null
        && FIRST.equals(first.strip())
        && REASON.equals(baseName(headers.get(size - 2)))
        && FIX.equals(baseName(headers.get(size - 1)));
  }

  public static String baseName(String header) {
    if (header == null) {
      return "";
    }
    String stripped = header.strip();
    if (stripped.length() > NAME_MAX_LENGTH) {
      return "";
    }
    int end = stripped.length();
    if (end == 0 || stripped.charAt(end - 1) != ')') {
      return stripped;
    }
    int digits = end - 2;
    while (digits >= 0 && isAsciiDigit(stripped.charAt(digits))) {
      digits--;
    }
    if (digits == end - 2 || digits < 0 || stripped.charAt(digits) != '(') {
      return stripped;
    }
    int cut = digits;
    while (cut > 0 && isAsciiWhitespace(stripped.charAt(cut - 1))) {
      cut--;
    }
    return stripped.substring(0, cut);
  }

  private static boolean isAsciiWhitespace(char c) {
    return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == '\u000B';
  }

  private static boolean isAsciiDigit(char c) {
    return c >= '0' && c <= '9';
  }
}
