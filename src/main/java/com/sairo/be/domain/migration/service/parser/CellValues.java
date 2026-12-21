package com.sairo.be.domain.migration.service.parser;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.LocalTime;
import org.apache.poi.ss.usermodel.DateUtil;

final class CellValues {

  static final int MAX_PADDED_LENGTH = 24;

  private CellValues() {}

  static String plain(double value) {
    if (value == Math.rint(value) && Math.abs(value) < 1e15) {
      return Long.toString((long) value);
    }
    return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
  }

  static String zeroPadded(double value, String formatString) {
    if (formatString == null || !(value >= 0) || value != Math.rint(value) || value >= 1e15) {
      return null;
    }
    StringBuilder template = new StringBuilder();
    int placeholders = 0;
    int length = formatString.length();
    for (int index = 0; index < length; index++) {
      if (template.length() > MAX_PADDED_LENGTH) {
        return null;
      }
      char current = formatString.charAt(index);
      if (current == '0') {
        template.append('0');
        placeholders++;
      } else if (isSeparator(current)) {
        template.append(current);
      } else if (current == '\\'
          && index + 1 < length
          && isSeparator(formatString.charAt(index + 1))) {
        template.append(formatString.charAt(++index));
      } else if (current == '"') {
        int close = formatString.indexOf('"', index + 1);
        if (close < 0) {
          return null;
        }
        for (int quoted = index + 1; quoted < close; quoted++) {
          if (!isSeparator(formatString.charAt(quoted))) {
            return null;
          }
        }
        template.append(formatString, index + 1, close);
        index = close;
      } else {
        return null;
      }
    }
    String digits = Long.toString((long) value);
    if (template.length() > MAX_PADDED_LENGTH
        || placeholders == 0
        || digits.length() >= placeholders) {
      return null;
    }
    String padded = "0".repeat(placeholders - digits.length()) + digits;
    StringBuilder result = new StringBuilder();
    int next = 0;
    for (int index = 0; index < template.length(); index++) {
      char current = template.charAt(index);
      result.append(current == '0' ? padded.charAt(next++) : current);
    }
    return result.toString();
  }

  private static boolean isSeparator(char value) {
    return value == '-' || value == ' ' || value == '(' || value == ')';
  }

  static String date(double value) {
    if (!DateUtil.isValidExcelDate(value)) {
      return plain(value);
    }
    LocalDateTime dateTime = DateUtil.getLocalDateTime(value);
    if (dateTime.toLocalTime().equals(LocalTime.MIDNIGHT)) {
      return dateTime.toLocalDate().toString();
    }
    return dateTime.toLocalDate() + " " + dateTime.toLocalTime().withNano(0);
  }
}
