package com.sairo.be.domain.migration.service.parser;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.regex.Pattern;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;

final class CellValues {

  private static final Pattern DIGIT_PLACEHOLDER = Pattern.compile("^0{2,}$");

  private CellValues() {}

  static String number(
      double value, int formatIndex, String formatString, DataFormatter formatter) {
    if (formatString != null
        && value >= 0
        && value == Math.rint(value)
        && value < 1e15
        && DIGIT_PLACEHOLDER.matcher(formatString).matches()) {
      return formatter.formatRawCellContents(value, formatIndex, formatString);
    }
    return plain(value);
  }

  static String plain(double value) {
    if (value == Math.rint(value) && Math.abs(value) < 1e15) {
      return Long.toString((long) value);
    }
    return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
  }

  static String date(double value, boolean use1904) {
    if (!DateUtil.isValidExcelDate(value)) {
      return plain(value);
    }
    LocalDateTime dateTime = DateUtil.getLocalDateTime(value, use1904);
    if (dateTime.toLocalTime().equals(LocalTime.MIDNIGHT)) {
      return dateTime.toLocalDate().toString();
    }
    return dateTime.toLocalDate() + " " + dateTime.toLocalTime().withNano(0);
  }
}
