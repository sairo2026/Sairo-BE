package com.sairo.be.domain.customer.service;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SensitiveDataDetector {

  private static final Pattern RESIDENT_NUMBER =
      Pattern.compile("(?<!\\d)\\d{6}[- ]?[1-8]\\d{6}(?!\\d)");
  private static final Pattern DIGIT_RUN = Pattern.compile("(?<!\\d)\\d(?:[\\d-]{7,22})\\d(?!\\d)");
  private static final Pattern PHONE_LIKE =
      Pattern.compile("^(?:0\\d{1,2}|050\\d)-?\\d{3,4}-?\\d{4}$");
  private static final Pattern BUSINESS_NUMBER =
      Pattern.compile(
          "사업자\\s*+(?:등록\\s*+)?번호\\s*+(?:[(（][^)）]*+[)）])?+[\\s:=：]*+\\d{3}-\\d{2}-\\d{5}(?!\\d)");
  private static final Pattern INTERNATIONAL_PHONE =
      Pattern.compile(
          "\\+\\d{1,3}[\\s-]?(?:\\(0\\))?[\\s-]?\\d{1,2}[\\s-]?\\d{3,4}[\\s-]?\\d{4}(?!\\d)");
  private static final int ACCOUNT_MIN_DIGITS = 10;
  private static final int ACCOUNT_MAX_DIGITS = 16;

  private SensitiveDataDetector() {}

  public static boolean detectIdentityNumber(String text) {
    return text != null && !text.isEmpty() && RESIDENT_NUMBER.matcher(text).find();
  }

  static long countDistinctIdentityNumbers(String text) {
    return RESIDENT_NUMBER
        .matcher(text)
        .results()
        .map(match -> match.group().replace("-", "").replace(" ", ""))
        .distinct()
        .count();
  }

  public static String withoutLabeledBusinessNumbers(String text) {
    return text == null || !text.contains("사업자")
        ? text
        : BUSINESS_NUMBER.matcher(text).replaceAll("사업자번호");
  }

  public static boolean isDomesticPhone(String text) {
    return PHONE_LIKE.matcher(text).matches();
  }

  public static boolean detect(String text) {
    if (text == null || text.isEmpty()) {
      return false;
    }
    if (RESIDENT_NUMBER.matcher(text).find()) {
      return true;
    }
    String unlabeled = withoutLabeledBusinessNumbers(text);
    Matcher matcher =
        DIGIT_RUN.matcher(
            unlabeled.indexOf('+') < 0
                ? unlabeled
                : INTERNATIONAL_PHONE.matcher(unlabeled).replaceAll("국제전화"));
    while (matcher.find()) {
      String token = matcher.group();
      if (PHONE_LIKE.matcher(token).matches()) {
        continue;
      }
      int digits = token.replace("-", "").length();
      if (digits >= ACCOUNT_MIN_DIGITS && digits <= ACCOUNT_MAX_DIGITS) {
        return true;
      }
    }
    return false;
  }
}
