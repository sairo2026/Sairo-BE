package com.sairo.be.global.support;

import java.sql.SQLException;
import java.util.regex.Pattern;

public final class LogMasking {

  private static final String MASK = "***";
  private static final int TOKEN_VISIBLE = 4;
  private static final Pattern SQL_STATE = Pattern.compile("[0-9A-Z]{5}");
  private static final Pattern EMAIL_PATTERN =
      Pattern.compile("([A-Za-z0-9._%+-])[A-Za-z0-9._%+-]*(@[A-Za-z0-9.-]+\\.[A-Za-z]{2,})");
  private static final Pattern PHONE_PATTERN =
      Pattern.compile("(?<![0-9])01[016789][- ]?[0-9]{3,4}[- ]?([0-9]{4})(?![0-9])");
  private static final Pattern SECRET_PARAMETER_PATTERN =
      Pattern.compile(
          "(?i)(token|ticket|code|password|newPassword|secret|billingKey|authKey|paymentKey|secretKey|apiKey)=([^&\\s\"]+)");

  private static final Pattern LINK_PATH_TOKEN_PATTERN =
      Pattern.compile(
          "(?i)(/api/public/(?:[a-z-]+-visit-links|approver-property-links)/)[^/\\s?\"]+");

  private static final Pattern JSON_LINK_TOKEN_PATTERN =
      Pattern.compile(
          "(?i)(\"(?:token|linkToken|previousToken|mergeTicket|access_?token|refresh_?token|id_?token)\"\\s*:\\s*\")(?:[^\"\\\\]|\\\\.)*+(\"|$)");

  private static final Pattern BEARER_PATTERN =
      Pattern.compile(
          "(?i)(\\bauthorization[\"']?\\s*[:=]\\s*[\\[\"']*\\s*bearer\\s+"
              + "|\\bbearer\\s+(?=[A-Za-z0-9._~+/=-]{20}))[^\\s\"',;\\]}]++");

  private LogMasking() {}

  public static String sqlState(Throwable failure) {
    Throwable cause = failure;
    for (int depth = 0; cause != null && depth < 32; depth++) {
      if (cause instanceof SQLException sql
          && sql.getSQLState() != null
          && SQL_STATE.matcher(sql.getSQLState()).matches()) {
        return sql.getSQLState();
      }
      cause = cause.getCause();
    }
    return "UNKNOWN";
  }

  /**
   * 외부 입력을 로그 한 줄에 안전하게 넣도록 제어 문자, 줄 구분 문자, 방향 제어·제로폭 문자를 지우고 길이를 제한한다. 길이는 UTF-16 단위로 세되 서러게이트 쌍은
   * 자르지 않는다.
   */
  public static String sanitizeForLog(String value, int maxLength) {
    if (value == null) {
      return null;
    }
    StringBuilder cleaned = new StringBuilder(Math.min(value.length(), maxLength));
    boolean truncated = false;
    for (int i = 0; i < value.length(); ) {
      int codePoint = value.codePointAt(i);
      i += Character.charCount(codePoint);
      if (isInvisibleOrControl(codePoint)) {
        continue;
      }
      if (cleaned.length() + Character.charCount(codePoint) > maxLength) {
        truncated = true;
        break;
      }
      cleaned.appendCodePoint(codePoint);
    }
    return truncated ? cleaned + "..." : cleaned.toString();
  }

  private static boolean isInvisibleOrControl(int codePoint) {
    return Character.isISOControl(codePoint)
        || codePoint == 0x2028
        || codePoint == 0x2029
        || (codePoint >= 0x200B && codePoint <= 0x200F)
        || (codePoint >= 0x202A && codePoint <= 0x202E)
        || codePoint == 0x2060
        || (codePoint >= 0x2066 && codePoint <= 0x2069)
        || codePoint == 0xFEFF;
  }

  public static String email(String email) {
    if (email == null || email.isBlank()) {
      return MASK;
    }
    int at = email.indexOf('@');
    if (at <= 0) {
      return MASK;
    }
    return email.charAt(0) + MASK + email.substring(at);
  }

  public static String phone(String phone) {
    if (phone == null || phone.isBlank()) {
      return MASK;
    }
    String digits = phone.replaceAll("\\D", "");
    if (digits.length() < 4) {
      return MASK;
    }
    return MASK + digits.substring(digits.length() - 4);
  }

  public static String token(String token) {
    if (token == null || token.length() <= TOKEN_VISIBLE * 2) {
      return MASK;
    }
    return token.substring(0, TOKEN_VISIBLE) + MASK;
  }

  public static String maskSensitive(String text) {
    if (text == null) {
      return null;
    }
    String masked = EMAIL_PATTERN.matcher(text).replaceAll("$1" + MASK + "$2");
    masked = PHONE_PATTERN.matcher(masked).replaceAll(MASK + "$1");
    masked = LINK_PATH_TOKEN_PATTERN.matcher(masked).replaceAll("$1" + MASK);
    masked = BEARER_PATTERN.matcher(masked).replaceAll("$1" + MASK);
    masked = JSON_LINK_TOKEN_PATTERN.matcher(masked).replaceAll("$1" + MASK + "$2");
    return SECRET_PARAMETER_PATTERN.matcher(masked).replaceAll("$1=" + MASK);
  }
}
