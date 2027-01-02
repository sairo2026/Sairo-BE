package com.sairo.be.global.support;

import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PhoneNumbers {

  private static final Pattern MOBILE = Pattern.compile("^(01[016789])-?(\\d{3,4})-?(\\d{4})$");

  private static final Pattern MOBILE_WITHOUT_ZERO_CHARACTERS = Pattern.compile("^[0-9()\\- ]+$");
  private static final Pattern MOBILE_WITHOUT_ZERO_DIGITS = Pattern.compile("^1[016789]\\d{7,8}$");
  private static final Pattern MOBILE_SHAPE_WITHOUT_ZERO =
      Pattern.compile("^\\(?1[016789]\\)?[- ]*\\d{3,4}[- ]*\\d{4}$");
  private static final Pattern LANDLINE_WITHOUT_ZERO =
      Pattern.compile("^(?:2\\d{7,8}|[3-6][1-5]\\d{7,8})$");

  private static final Pattern RESTORABLE_MOBILE =
      Pattern.compile("^\\(?(10)\\)?[- ]?(\\d{4})[- ]?(\\d{4})$");
  private static final Pattern MARKED_EXTENSION =
      Pattern.compile(
          "^((?:\\(?0\\d{1,3}\\)?[- ]?\\d{3,4}|1[5-9]\\d{2})[- ]?\\d{4})[\\s,(/-]*"
              + "(?:내선(?:번호)?|구내|교환|extension|ext|x|#)[\\s.:#-]*(\\d{1,5})\\s*\\)?$",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern PLAIN_EXTENSION =
      Pattern.compile(
          "^((?:0\\d{1,3}-\\d{3,4}|1[5-9]\\d{2})-\\d{4})\\s*"
              + "(?:\\(\\s*(\\d{1,5})\\s*\\)|-\\s*(\\d{1,5}))$");

  private static final Pattern CONTACT_CHARACTERS = Pattern.compile("^\\+?[0-9()\\- ]+$");
  private static final int CONTACT_MAX_LENGTH = 30;
  private static final int CONTACT_MIN_DIGITS = 7;
  private static final int CONTACT_MAX_DIGITS = 15;

  private PhoneNumbers() {}

  public static Optional<String> normalize(String raw) {
    if (raw == null) {
      return Optional.empty();
    }
    String value = raw.strip();
    if (!value.startsWith("01")) {
      return Optional.empty();
    }
    Matcher matcher = MOBILE.matcher(value);
    if (!matcher.matches()) {
      return Optional.empty();
    }
    return Optional.of(matcher.group(1) + "-" + matcher.group(2) + "-" + matcher.group(3));
  }

  public static boolean missingMobileLeadingZero(String raw) {
    if (raw == null) {
      return false;
    }
    String value = raw.strip();
    return firstDigit(value) == '1'
        && MOBILE_WITHOUT_ZERO_CHARACTERS.matcher(value).matches()
        && MOBILE_WITHOUT_ZERO_DIGITS.matcher(value.replaceAll("\\D", "")).matches();
  }

  public static Optional<String> restoreMobileLeadingZero(String raw) {
    if (raw == null) {
      return Optional.empty();
    }
    Matcher matcher = RESTORABLE_MOBILE.matcher(raw.strip());
    return matcher.matches()
        ? Optional.of("0" + matcher.group(1) + "-" + matcher.group(2) + "-" + matcher.group(3))
        : Optional.empty();
  }

  public static Optional<String> numberBeforeExtension(String raw) {
    if (raw == null || raw.length() > CONTACT_MAX_LENGTH) {
      return Optional.empty();
    }
    for (Pattern pattern : List.of(MARKED_EXTENSION, PLAIN_EXTENSION)) {
      Matcher matcher = pattern.matcher(raw.strip());
      if (matcher.matches()) {
        return Optional.of(matcher.group(1));
      }
    }
    return Optional.empty();
  }

  public static boolean isMobileWithoutLeadingZero(String raw) {
    return raw != null && MOBILE_SHAPE_WITHOUT_ZERO.matcher(raw.strip()).matches();
  }

  private static char firstDigit(String value) {
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c >= '0' && c <= '9') {
        return c;
      }
    }
    return 0;
  }

  public static boolean suspectsLandlineLeadingZero(String raw) {
    if (raw == null) {
      return false;
    }
    String digits = raw.strip().replace("-", "").replace(" ", "");
    return LANDLINE_WITHOUT_ZERO.matcher(digits).matches();
  }

  public static boolean isContactNumber(String raw) {
    if (raw == null) {
      return false;
    }
    String value = raw.strip();
    if (value.length() > CONTACT_MAX_LENGTH || !CONTACT_CHARACTERS.matcher(value).matches()) {
      return false;
    }
    long digits = value.chars().filter(c -> c >= '0' && c <= '9').count();
    return digits >= CONTACT_MIN_DIGITS && digits <= CONTACT_MAX_DIGITS;
  }
}
