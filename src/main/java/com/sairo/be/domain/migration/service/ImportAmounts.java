package com.sairo.be.domain.migration.service;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ImportAmounts {

  private static final BigDecimal EOK = new BigDecimal("100000000");
  private static final BigDecimal MAN = new BigDecimal("10000");
  private static final Pattern NUMBER = Pattern.compile("[\\d,]+");
  private static final Pattern GROUPED = Pattern.compile("\\d+|\\d{1,3}(,\\d{3})+");
  private static final Pattern DIGIT_GAP = Pattern.compile("\\d\\s+\\d");
  private static final Pattern DECIMAL = Pattern.compile("\\d+(\\.\\d+)?");
  private static final Pattern BELOW_MAN =
      Pattern.compile("(?:([1-9])천)?(?:([1-9])백)?(?:([1-9])십)?(\\d{1,4})?");
  private static final Pattern PLAIN_MAN_WON = Pattern.compile("(?<![십백천])만원");
  private static final Pattern HEADER_WORD = Pattern.compile("[^가-힣a-z$]+");
  private static final Pattern WON_WORD = Pattern.compile("(단위)?(원|krw)(단위)?");
  private static final Pattern UNKNOWN_UNIT =
      Pattern.compile("(단위)?([십백천]?[만억]|만억|[십백천])원?(단위)?|.*([십백천]?만|[십백천만]?억|[십백천])원|\\$|엔");
  private static final Pattern SCALED_WORD =
      Pattern.compile("[십백천]만?원|[십백천]만|억원|^억|^[십백천만억]+기준|달러|usd|엔화|jpy|유로|eur|위안|cny");

  private static final Pattern NUMBERED_UNIT =
      Pattern.compile(
          "\\p{Nd}[\\p{Nd},.]*\\s*([십백천만억원]|krw|won)"
              + "|(?<![가-힣])[일이삼사오육칠팔구][십백천만억]+\\s*원"
              + "|(?<![a-z])[x×*]\\s*\\p{Nd}|단위\\s*[:：]?\\s*\\p{Nd}|\\p{Nd}\\s*\\^"
              + "|\\p{Nd}\\s*배|[/÷]\\s*1[0,]{2,}|1e\\p{Nd}|\\p{Nd}의\\s*\\p{Nd}+\\s*승"
              + "|[⁰¹²³⁴⁵⁶⁷⁸⁹]"
              + "|[(\\[（]\\s*1[0,]{2,}");

  private ImportAmounts() {}

  static boolean headerMultiplied(String header) {
    return header != null && NUMBERED_UNIT.matcher(header.toLowerCase(Locale.ROOT)).find();
  }

  static boolean headerUnitUnclear(String header) {
    if (header == null) {
      return false;
    }
    String lower = header.toLowerCase(Locale.ROOT);
    String text = PLAIN_MAN_WON.matcher(lower).replaceAll(" ");
    boolean manWon = !text.equals(lower);
    return HEADER_WORD
        .splitAsStream(text)
        .anyMatch(
            word ->
                UNKNOWN_UNIT.matcher(word).matches()
                    || SCALED_WORD.matcher(word).find()
                    || (manWon && WON_WORD.matcher(word).matches()));
  }

  static Optional<BigDecimal> readKorean(String raw) {
    Matcher numbers = NUMBER.matcher(raw);
    while (numbers.find()) {
      if (!GROUPED.matcher(numbers.group()).matches()) {
        return Optional.empty();
      }
    }
    if (DIGIT_GAP.matcher(raw).find()) {
      return Optional.empty();
    }
    String text = raw.replace(",", "").replaceAll("\\s+", "");
    boolean won = text.endsWith("원");
    if (won) {
      text = text.substring(0, text.length() - 1);
    }
    if (text.isEmpty()) {
      return Optional.empty();
    }
    BigDecimal total = BigDecimal.ZERO;
    int eok = text.indexOf('억');
    if (eok >= 0) {
      String head = text.substring(0, eok);
      text = text.substring(eok + 1);
      if (!DECIMAL.matcher(head).matches() || (head.contains(".") && !text.isEmpty())) {
        return Optional.empty();
      }
      total = new BigDecimal(head).multiply(EOK);
    }
    int man = text.indexOf('만');
    if (man >= 0) {
      int count = belowMan(text.substring(0, man));
      if (count < 0) {
        return Optional.empty();
      }
      total = total.add(MAN.multiply(BigDecimal.valueOf(count)));
      text = text.substring(man + 1);
    }
    if (!text.isEmpty()) {
      int rest = belowMan(text);
      boolean digitsLast = Character.isDigit(text.charAt(text.length() - 1));
      boolean manOmitted = eok >= 0 && man < 0;
      boolean clear =
          manOmitted ? !won && !digitsLast && !text.endsWith("십") : won || man >= 0 && !digitsLast;
      if (rest < 0 || !clear) {
        return Optional.empty();
      }
      BigDecimal amount = BigDecimal.valueOf(rest);
      total = total.add(manOmitted ? MAN.multiply(amount) : amount);
    }
    return total.stripTrailingZeros().scale() > 0 ? Optional.empty() : Optional.of(total);
  }

  private static int belowMan(String text) {
    Matcher matcher = BELOW_MAN.matcher(text);
    if (text.isEmpty() || !matcher.matches()) {
      return -1;
    }
    int total = 0;
    int smallest = 10_000;
    int[] units = {1_000, 100, 10};
    for (int index = 0; index < units.length; index++) {
      if (matcher.group(index + 1) != null) {
        total += Integer.parseInt(matcher.group(index + 1)) * units[index];
        smallest = units[index];
      }
    }
    int digits = matcher.group(4) == null ? 0 : Integer.parseInt(matcher.group(4));
    return digits < smallest ? total + digits : -1;
  }
}
