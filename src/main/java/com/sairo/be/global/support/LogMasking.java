package com.sairo.be.global.support;

import java.util.regex.Pattern;

public final class LogMasking {

  private static final String MASK = "***";
  private static final int TOKEN_VISIBLE = 4;
  private static final Pattern EMAIL_PATTERN =
      Pattern.compile("([A-Za-z0-9._%+-])[A-Za-z0-9._%+-]*(@[A-Za-z0-9.-]+\\.[A-Za-z]{2,})");
  private static final Pattern PHONE_PATTERN =
      Pattern.compile("(?<![0-9])01[016789][- ]?[0-9]{3,4}[- ]?([0-9]{4})(?![0-9])");
  private static final Pattern SECRET_PARAMETER_PATTERN =
      Pattern.compile("(?i)(token|ticket|code|password|newPassword|secret)=([^&\\s\"]+)");

  private static final Pattern LINK_PATH_TOKEN_PATTERN =
      Pattern.compile(
          "(?i)(/api/public/(?:[a-z-]+-visit-links|approver-property-links)/)[^/\\s?\"]+");

  private LogMasking() {}

  /** 외부 입력을 로그 한 줄에 안전하게 넣도록 제어 문자와 줄 구분 문자를 지우고 길이를 제한한다. */
  public static String sanitizeForLog(String value, int maxLength) {
    if (value == null) {
      return null;
    }
    StringBuilder cleaned = new StringBuilder(Math.min(value.length(), maxLength));
    boolean truncated = false;
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (Character.isISOControl(ch) || ch == '\u2028' || ch == '\u2029') {
        continue;
      }
      if (cleaned.length() >= maxLength) {
        truncated = true;
        break;
      }
      cleaned.append(ch);
    }
    return truncated ? cleaned + "..." : cleaned.toString();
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
    return SECRET_PARAMETER_PATTERN.matcher(masked).replaceAll("$1=" + MASK);
  }
}
