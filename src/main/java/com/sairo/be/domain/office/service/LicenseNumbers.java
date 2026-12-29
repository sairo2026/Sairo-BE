package com.sairo.be.domain.office.service;

import com.sairo.be.global.error.FieldErrorCode;
import java.text.Normalizer;
import java.util.regex.Pattern;

final class LicenseNumbers {

  static final String CHECK_FORMAT = "CHECK_FORMAT";
  static final String DASHES = "\u2010\u2011\u2012\u2013\u2014\u2015\u2212\u2500\uFE58\uFE63\uFF0D";
  static final String HYPHENS = "-".repeat(DASHES.length());

  private static final String FIELD = "realEstateLicenseNumber";
  private static final int MAX_LENGTH = 30;
  private static final Pattern ANY_DASH = Pattern.compile("[" + DASHES + "]");
  private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cc}\\p{Cf}&&[^\\s]]");
  private static final Pattern SPACES = Pattern.compile("[\\s\\p{Z}]+");
  private static final Pattern AROUND_HYPHEN = Pattern.compile(" ?- ?");
  private static final Pattern COMMON_FORMAT =
      Pattern.compile("(?:제 ?)?\\d{5}-\\d{4}-\\d{5}(?: ?호)?");

  private LicenseNumbers() {}

  static String normalize(String raw) {
    String value = Normalizer.normalize(raw, Normalizer.Form.NFKC);
    value = ANY_DASH.matcher(value).replaceAll("-");
    value = INVISIBLE.matcher(value).replaceAll("");
    value = SPACES.matcher(value).replaceAll(" ").strip();
    return AROUND_HYPHEN.matcher(value).replaceAll("-");
  }

  static String requireRegistrable(String raw, String businessNumber) {
    String value = normalize(raw);
    if (value.isEmpty()) {
      throw OfficeInputRules.invalid(FIELD, FieldErrorCode.REQUIRED, "개설등록번호를 입력해 주세요.");
    }
    if (value.length() > MAX_LENGTH) {
      throw OfficeInputRules.invalid(FIELD, FieldErrorCode.TOO_LONG, "개설등록번호가 너무 깁니다.");
    }
    if (value.replace("-", "").replace(" ", "").equals(businessNumber)) {
      throw OfficeInputRules.invalid(
          FIELD, FieldErrorCode.INVALID_VALUE, "사업자등록번호와 같은 번호입니다. 중개사무소 개설등록증의 개설등록번호를 입력해 주세요.");
    }
    return value;
  }

  static String notice(String normalized) {
    return COMMON_FORMAT.matcher(normalized).matches() ? null : CHECK_FORMAT;
  }

  static String comparisonKey(String normalized) {
    return normalized.replace(" ", "");
  }
}
