package com.sairo.be.global.support;

import java.util.regex.Matcher;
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

  /**
   * API_KEY_ACCESS_DENIED 같은 공급자 오류 코드 모양이다. 대문자 단어를 밑줄로 이은 식별자만 해당한다. 인증번호는 숫자이고 토큰은 대소문자가 섞인 임의
   * 문자열이라 이 모양이 아니다. code 값이 이 모양일 때만 남기고 끝에 붙은 쉼표·마침표·닫는 괄호는 허용한다.
   */
  private static final Pattern PROVIDER_ERROR_CODE =
      Pattern.compile("[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+[,;.)]*");

  private static final Pattern LINK_PATH_TOKEN_PATTERN =
      Pattern.compile(
          "(?i)(/api/public/(?:[a-z-]+-visit-links|approver-property-links)/)[^/\\s?\"]+");

  private LogMasking() {}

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
    return SECRET_PARAMETER_PATTERN
        .matcher(masked)
        .replaceAll(
            match ->
                "code".equalsIgnoreCase(match.group(1))
                        && PROVIDER_ERROR_CODE.matcher(match.group(2)).matches()
                    ? Matcher.quoteReplacement(match.group())
                    : Matcher.quoteReplacement(match.group(1) + "=" + MASK));
  }
}
