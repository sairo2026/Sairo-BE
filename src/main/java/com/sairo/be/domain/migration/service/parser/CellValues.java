package com.sairo.be.domain.migration.service.parser;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.Map;
import org.apache.poi.ss.usermodel.DateUtil;

final class CellValues {

  static final int MAX_PADDED_LENGTH = 24;
  static final int MAX_FORMAT_LENGTH = 64;
  static final int MIN_PHONE_DIGITS = 9;
  static final int MAX_PHONE_DIGITS = 11;
  static final int MAX_CACHED_FORMATS = 64;

  private CellValues() {}

  static String plain(double value) {
    if (value == Math.rint(value) && Math.abs(value) < 1e15) {
      return Long.toString((long) value);
    }
    return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
  }

  static String zeroPadded(double value, String formatString) {
    if (!paddable(value, formatString)) {
      return null;
    }
    return apply(value, parseTemplate(formatString));
  }

  static String phoneForm(String padded) {
    if (padded == null) {
      return null;
    }
    int digits = 0;
    for (int index = 0; index < padded.length(); index++) {
      char current = padded.charAt(index);
      if (current >= '0' && current <= '9') {
        if (digits == 0 && current != '0') {
          return null;
        }
        digits++;
      } else if (!isSeparator(current)) {
        return null;
      }
    }
    return digits >= MIN_PHONE_DIGITS && digits <= MAX_PHONE_DIGITS ? padded : null;
  }

  private static boolean paddable(double value, String formatString) {
    return formatString != null && value >= 0 && value == Math.rint(value) && value < 1e15;
  }

  private static String apply(double value, Template template) {
    if (template == null) {
      return null;
    }
    String digits = Long.toString((long) value);
    if (digits.length() >= template.placeholders()) {
      return null;
    }
    String padded = "0".repeat(template.placeholders() - digits.length()) + digits;
    StringBuilder result = new StringBuilder(template.pattern().length());
    int next = 0;
    for (int index = 0; index < template.pattern().length(); index++) {
      char current = template.pattern().charAt(index);
      result.append(current == '0' ? padded.charAt(next++) : current);
    }
    return result.toString();
  }

  private static Template parseTemplate(String formatString) {
    int length = formatString.length();
    if (length > MAX_FORMAT_LENGTH) {
      return null;
    }
    StringBuilder template = new StringBuilder();
    int placeholders = 0;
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
    if (template.length() > MAX_PADDED_LENGTH || placeholders == 0) {
      return null;
    }
    return new Template(template.toString(), placeholders);
  }

  private record Template(String pattern, int placeholders) {}

  static final class PaddingFormats {

    private static final Template NONE = new Template("", 0);

    private final Map<String, Template> templates = new HashMap<>();

    String zeroPadded(double value, String formatString) {
      if (!paddable(value, formatString) || formatString.length() > MAX_FORMAT_LENGTH) {
        return null;
      }
      Template template = templates.get(formatString);
      if (template == null) {
        template = parseTemplate(formatString);
        if (templates.size() < MAX_CACHED_FORMATS) {
          templates.put(formatString, template == null ? NONE : template);
        }
      }
      return template == NONE ? null : phoneForm(apply(value, template));
    }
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
