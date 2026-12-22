package com.sairo.be.domain.migration.service.parser;

import com.sairo.be.domain.customer.service.SensitiveDataDetector;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Locale;
import java.util.regex.Pattern;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;

final class CellValues {

  private static final DataFormatter ZERO_PADDED_FORMATTER = new DataFormatter(Locale.US);
  private static final Pattern FORMAT_LITERALS = Pattern.compile("\"[^\"]*\"|\\\\.|_.|\\*.");
  private static final int ZERO_PADDED_MIN_PLACEHOLDERS = 9;
  private static final Pattern PHONE_DIGITS =
      Pattern.compile("^(?:01[016789]\\d{7,8}|02\\d{7,8}|0[3-6][1-5]\\d{7,8})$");

  private CellValues() {}

  static String numeric(double value, int formatIndex, String formatString) {
    if (value == Math.rint(value) && value >= 0 && value < 1e15 && zeroPaddedFormat(formatString)) {
      String formatted =
          ZERO_PADDED_FORMATTER.formatRawCellContents(value, formatIndex, formatString);
      if (phoneShaped(formatted) && !SensitiveDataDetector.detect(plain(value))) {
        return formatted;
      }
    }
    return plain(value);
  }

  private static boolean phoneShaped(String formatted) {
    return PHONE_DIGITS.matcher(formatted.replaceAll("[-\\s()]", "")).matches();
  }

  static boolean zeroPaddedFormat(String formatString) {
    if (formatString == null) {
      return false;
    }
    String section = formatString.split(";", 2)[0];
    String placeholders =
        FORMAT_LITERALS.matcher(section).replaceAll("").replaceAll("[-\\s()]", "");
    return placeholders.length() >= ZERO_PADDED_MIN_PLACEHOLDERS
        && placeholders.chars().allMatch(c -> c == '0');
  }

  static String plain(double value) {
    if (value == Math.rint(value) && Math.abs(value) < 1e15) {
      return Long.toString((long) value);
    }
    return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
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
