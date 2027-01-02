package com.sairo.be.domain.customer.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

record FieldSearchQuery(String text, List<String> words, Unit unit, String digits) {

  static final int MAX_LENGTH = 50;
  private static final int MIN_LENGTH = 2;
  private static final int LAST_DIGITS = 4;
  private static final int SHORT_NUMBER = 2;

  record Unit(String dong, String ho, boolean explicit) {

    Unit {
      dong = withoutLeadingZeros(dong);
      ho = withoutLeadingZeros(ho);
    }

    private static String withoutLeadingZeros(String number) {
      return number == null ? null : number.replaceFirst("^0+(?=.)", "");
    }
  }

  private static final Pattern SPACES =
      Pattern.compile("[\\s\\p{Cntrl}]+", Pattern.UNICODE_CHARACTER_CLASS);
  private static final Pattern NUMBERS_ONLY = Pattern.compile("[0-9][0-9 .-]*");
  private static final Pattern NAMED_UNIT =
      Pattern.compile("(?:^|(?<= ))(?:제?(?<dong>[0-9]{1,4})동 ?)?(?:제?(?<ho>[0-9]{1,5})호?)?$");
  private static final Pattern DASHED_UNIT =
      Pattern.compile("(?:^|(?<= ))(?<dong>[0-9]{1,4})-(?<ho>[0-9]{2,5})호?$");
  private static final Pattern ATTACHED_UNIT =
      Pattern.compile("(?<=[^0-9 -])(?:(?<dong>[0-9]{1,4})동 ?)?(?<ho>[0-9]{1,5})호$");
  private static final Pattern NAME_AND_LAST_DIGITS = Pattern.compile("(.*[^0-9 ]) ([0-9]{4})");

  static FieldSearchQuery parse(String raw) {
    String text =
        raw == null
            ? ""
            : SPACES
                .matcher(Normalizer.normalize(raw, Normalizer.Form.NFKC))
                .replaceAll(" ")
                .strip()
                .toLowerCase(Locale.ROOT);
    String solid = text.replace(" ", "");
    if (solid.codePointCount(0, solid.length()) < MIN_LENGTH) {
      throw invalid(FieldErrorCode.TOO_SHORT, "두 글자 이상 입력해 주세요.");
    }
    if (text.length() > MAX_LENGTH) {
      throw invalid(FieldErrorCode.TOO_LONG, "검색어는 50자까지 입력할 수 있습니다.");
    }
    String digits = null;
    if (NUMBERS_ONLY.matcher(text).matches()) {
      digits = text.replaceAll("[^0-9]", "");
    }
    Matcher dashed = DASHED_UNIT.matcher(text);
    if (dashed.find()) {
      return new FieldSearchQuery(
          text,
          words(text.substring(0, dashed.start())),
          new Unit(dashed.group("dong"), dashed.group("ho"), true),
          digits);
    }
    Matcher named = NAMED_UNIT.matcher(text);
    if (named.find() && (named.group("dong") != null || named.group("ho") != null)) {
      return new FieldSearchQuery(
          text,
          words(text.substring(0, named.start())),
          new Unit(
              named.group("dong"),
              named.group("ho"),
              named.group("dong") != null || text.endsWith("호")),
          digits);
    }
    Matcher attached = ATTACHED_UNIT.matcher(text);
    if (attached.find()) {
      return new FieldSearchQuery(
          text,
          words(text.substring(0, attached.start())),
          new Unit(attached.group("dong"), attached.group("ho"), true),
          digits);
    }
    return new FieldSearchQuery(text, words(text), null, digits);
  }

  boolean lastDigitsOnly() {
    return digits != null && digits.length() == LAST_DIGITS;
  }

  boolean partialPhone() {
    return digits != null && digits.length() > LAST_DIGITS;
  }

  boolean searchesPeopleByText() {
    return digits == null && (unit == null || !unit.explicit());
  }

  NameAndDigits nameAndLastDigits() {
    Matcher matcher = NAME_AND_LAST_DIGITS.matcher(text);
    return digits == null && matcher.matches()
        ? new NameAndDigits(matcher.group(1).strip(), matcher.group(2))
        : null;
  }

  record NameAndDigits(String name, String digits) {}

  boolean needsWordSearch() {
    if (partialPhone() && (unit == null || !words.isEmpty())) {
      return false;
    }
    if (unit != null) {
      return true;
    }
    return words.size() > 1;
  }

  boolean shortNumber() {
    return digits != null
        && words.isEmpty()
        && unit != null
        && !unit.explicit()
        && unit.ho().length() <= SHORT_NUMBER;
  }

  private static List<String> words(String text) {
    String stripped = text.strip();
    return stripped.isEmpty() ? List.of() : List.of(stripped.split(" "));
  }

  private static BusinessException invalid(FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem("query", code, message)));
  }
}
