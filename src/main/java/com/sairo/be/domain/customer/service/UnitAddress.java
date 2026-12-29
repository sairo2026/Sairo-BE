package com.sairo.be.domain.customer.service;

import java.text.Normalizer;
import java.util.Comparator;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

record UnitAddress(String dong, String ho, Integer floor) {

  private static final UnitAddress UNKNOWN = new UnitAddress(null, null, null);
  private static final String LETTER_DONG = "[A-Z가나다라마바사아자차카타파하]";
  private static final Pattern DONG =
      Pattern.compile(
          "(?:^|[^0-9A-Z])([0-9]{1,4}) ?동|(?:^|[^0-9A-Z가-힣])(" + LETTER_DONG + ") ?동(?![가-힣])");
  private static final Pattern HO =
      Pattern.compile("(?:^|[^0-9A-Z-])(B?[0-9]{1,5}(?:-[0-9]{1,3})?) ?호");
  private static final Pattern FLOOR = Pattern.compile("(?:^|[^0-9A-Z])(지하 ?|B)?([0-9]{1,3}) ?층");
  private static final Pattern DASHED = Pattern.compile("([0-9]{1,4}) ?- ?(B?[0-9]{2,5}) ?호?");
  private static final Pattern NUMBER = Pattern.compile("B?[0-9]{1,5}");

  static final Comparator<UnitAddress> ORDER =
      Comparator.comparing(UnitAddress::dong, Comparator.nullsLast(UnitAddress::natural))
          .thenComparing(UnitAddress::ho, Comparator.nullsLast(UnitAddress::natural));

  static UnitAddress parse(String detail) {
    if (detail == null || detail.isBlank()) {
      return UNKNOWN;
    }
    String text =
        Normalizer.normalize(detail, Normalizer.Form.NFKC)
            .toUpperCase(Locale.ROOT)
            .replaceAll("\\([^)]*\\)", " ")
            .strip();
    Matcher dashed = DASHED.matcher(text);
    if (dashed.matches()) {
      return new UnitAddress(number(dashed.group(1)), number(dashed.group(2)), null);
    }
    if (NUMBER.matcher(text).matches()) {
      return new UnitAddress(null, number(text), null);
    }
    Matcher floor = FLOOR.matcher(text);
    Integer level =
        floor.find()
            ? Integer.valueOf((floor.group(1) == null ? 1 : -1) * Integer.parseInt(floor.group(2)))
            : null;
    return new UnitAddress(first(DONG, text), first(HO, text), level);
  }

  static String dongOf(String value) {
    String text =
        Normalizer.normalize(value, Normalizer.Form.NFKC).strip().toUpperCase(Locale.ROOT);
    return text.isEmpty() ? null : number(text.replaceFirst("동$", ""));
  }

  static int compareDong(String left, String right) {
    return Comparator.nullsLast(UnitAddress::natural).compare(left, right);
  }

  private static String first(Pattern pattern, String text) {
    Matcher matcher = pattern.matcher(text);
    if (!matcher.find()) {
      return null;
    }
    return number(matcher.group(1) != null ? matcher.group(1) : matcher.group(2));
  }

  private static String number(String value) {
    return value.replaceFirst("^(B?)0+(?=[0-9])", "$1");
  }

  private static int natural(String left, String right) {
    int byKind = Integer.compare(kind(left), kind(right));
    if (byKind != 0) {
      return byKind;
    }
    int byNumber = Integer.compare(leading(left), leading(right));
    return byNumber != 0 ? byNumber : left.compareTo(right);
  }

  private static int kind(String value) {
    if (value.matches("B[0-9].*")) {
      return 0;
    }
    return Character.isDigit(value.charAt(0)) ? 1 : 2;
  }

  private static int leading(String value) {
    Matcher digits = Pattern.compile("^B?([0-9]{1,5})").matcher(value);
    return digits.find() ? Integer.parseInt(digits.group(1)) : 0;
  }
}
