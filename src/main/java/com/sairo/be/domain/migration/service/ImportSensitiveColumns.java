package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.customer.service.SensitiveDataDetector;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ImportSensitiveColumns {

  private static final Pattern SENSITIVE_HEADER =
      Pattern.compile(
          "주민등록|주민\\s*번호|외국인등록|외국인번호|여권|신용카드|체크카드|카드\\s*번호|cvc|cvv|비밀번호|비번|(?:도어락|현관|출입)\\s*번호|패스워드|password|passwd|otp|계좌\\s*번호|입금\\s*계좌|환불\\s*계좌|출금\\s*계좌|가상\\s*계좌|account\\s*(?:no|number)|resident|ssn",
          Pattern.CASE_INSENSITIVE);

  private static final List<String> AMOUNT_TOKENS =
      List.of(
          "가격", "금액", "보증", "월세", "전세", "매매", "권리", "관리비", "융자", "대출", "시세", "수수료", "잔금", "계약금",
          "중도금", "임대료", "만원", "price", "amount", "deposit", "rent");

  private static final Pattern PLAIN_AMOUNT =
      Pattern.compile("^(?:[0-9][0-9,.]*\\s*(?:억|천만|천|만|원)*\\s*)+$");

  private static final Pattern GROUPED_DIGITS =
      Pattern.compile(
          "(?<!\\d)(?:\\d{4}(?:[.\\s]\\d{4}){2,3}|\\d{4}[.\\s]\\d{6}[.\\s]\\d{5})(?!\\d)");
  private static final Pattern THOUSANDS_GROUPED = Pattern.compile("^\\d{1,3}(?:[.,\\s]\\d{3})+$");
  private static final Pattern SECRET_WORD =
      Pattern.compile(
          "(?:비밀번호|비번|(?:도어락|현관|출입)\\s*번호|패스워드|password|passwd|cvc|cvv)\\s*(?:[:=：]\\s*\\S|\\d{3,}|\\s[A-Za-z0-9!@#$%^&*]{4,})",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern STATUS_HEADER = Pattern.compile("(?:여부|유무|확인|변경|가능|필요|완료|상태)\\s*$");
  private static final Pattern STATUS_VALUE =
      Pattern.compile("^(?:[가-힣\\s]{1,8}|[yYnNoOxX]|yes|no|ok|-)$", Pattern.CASE_INSENSITIVE);
  private static final Pattern BUSINESS_NUMBER = Pattern.compile("\\d{3}-\\d{2}-\\d{5}");
  private static final Pattern BUSINESS_LABELED =
      Pattern.compile("사업자\\s*(?:등록\\s*)?번호\\s*[:=：]?\\s*\\d{3}-\\d{2}-\\d{5}");
  private static final Pattern BIG_NUMBER = Pattern.compile("(?<![\\d,.])\\d{10,13}(?![\\d,.])");
  private static final Pattern LONG_DIGIT_RUN = Pattern.compile("\\d{10,}");
  private static final Pattern PURE_GROUPS = Pattern.compile("^\\d[\\d.\\s-]*\\d$");
  private static final Pattern SEPARATOR = Pattern.compile("[.\\s]");

  private ImportSensitiveColumns() {}

  public static boolean isPlainAmount(String value) {
    if (value == null) {
      return false;
    }
    String text = value.strip();
    if (!PLAIN_AMOUNT.matcher(text).matches()) {
      return false;
    }
    if (THOUSANDS_GROUPED.matcher(text).matches()) {
      return true;
    }
    if (LONG_DIGIT_RUN.matcher(text).find()) {
      return false;
    }
    String compact = text.replaceAll("[\\s.]", "");
    return !(compact.chars().allMatch(Character::isDigit) && compact.length() >= 10);
  }

  public static boolean looksSensitiveText(String field, String text) {
    String cleaned = BUSINESS_LABELED.matcher(text).replaceAll("사업자번호");
    if (looksSensitive(field, cleaned) || SECRET_WORD.matcher(text).find()) {
      return true;
    }
    for (String line : text.split("\\R")) {
      int cut = line.indexOf(": ");
      if (cut > 0) {
        String label = line.substring(0, cut);
        String value = line.substring(cut + 2);
        if ((isSensitiveHeader(label) && !value.isBlank())
            || statusHoldsValue(label, value)
            || looksSensitive(label, value)) {
          return true;
        }
      }
    }
    return false;
  }

  public static boolean statusHoldsValue(String column, String value) {
    return column != null
        && value != null
        && !value.isBlank()
        && SENSITIVE_HEADER.matcher(column).find()
        && STATUS_HEADER.matcher(column.strip()).find()
        && !STATUS_VALUE.matcher(value.strip()).matches();
  }

  public static boolean blocksExtra(String column, String value) {
    if (value == null || value.isBlank()) {
      return false;
    }
    String text = value.replace("\r\n", "\n").replace('\r', '\n');
    return isSensitiveHeader(column)
        || statusHoldsValue(column, text)
        || looksLikeIdentityNumber(text)
        || looksSensitiveText(column, groupAmount(column, text));
  }

  public static boolean looksLikeSecretFor(String field, String value) {
    if (looksLikeSecret(value)) {
      return true;
    }
    return !ImportTargetFields.MAINTENANCE_FEE_AMOUNT.equals(field) && looksSensitive(null, value);
  }

  public static boolean looksLikeSecret(String value) {
    return looksLikeIdentityNumber(value) || (value != null && SECRET_WORD.matcher(value).find());
  }

  public static String groupAmount(String column, String value) {
    if (value == null || !isAmountLike(column)) {
      return value;
    }
    Matcher matcher = BIG_NUMBER.matcher(value);
    StringBuilder out = new StringBuilder();
    while (matcher.find()) {
      String digits = matcher.group();
      String grouped =
          digits.endsWith("0000")
              ? String.format(Locale.ROOT, "%,d", Long.parseLong(digits))
              : digits;
      matcher.appendReplacement(out, Matcher.quoteReplacement(grouped));
    }
    matcher.appendTail(out);
    return out.toString();
  }

  public static boolean looksLikeIdentityNumber(String value) {
    return value != null
        && (SensitiveDataDetector.detectIdentityNumber(value)
            || SensitiveDataDetector.detectIdentityNumber(value.replace('.', '-')));
  }

  public static boolean looksSensitive(String column, String value) {
    if (value == null || value.isEmpty()) {
      return false;
    }
    if (SensitiveDataDetector.detectIdentityNumber(value)
        || SensitiveDataDetector.detectIdentityNumber(value.replace('.', '-'))) {
      return true;
    }
    if (isAmountLike(column) && isPlainAmount(value)) {
      return false;
    }
    if (column != null
        && column.contains("사업자")
        && BUSINESS_NUMBER.matcher(value.strip()).matches()) {
      return false;
    }
    if (isAmountLike(column) && isAmountRange(value)) {
      return false;
    }
    if (SensitiveDataDetector.detect(value)) {
      return true;
    }
    String stripped = value.strip();
    if (PURE_GROUPS.matcher(stripped).matches()
        && SensitiveDataDetector.detect(SEPARATOR.matcher(stripped).replaceAll("-"))) {
      return true;
    }
    Matcher matcher = GROUPED_DIGITS.matcher(value);
    while (matcher.find()) {
      if (SensitiveDataDetector.detect(SEPARATOR.matcher(matcher.group()).replaceAll("-"))) {
        return true;
      }
    }
    return false;
  }

  private static boolean isAmountRange(String value) {
    String[] parts = value.split("[~～]");
    if (parts.length < 2) {
      return false;
    }
    for (String part : parts) {
      String trimmed = part.strip();
      if (!isPlainAmount(trimmed) && !trimmed.matches("^\\d{10,13}$")) {
        return false;
      }
    }
    return true;
  }

  public static boolean isSensitiveHeader(String column) {
    return column != null
        && SENSITIVE_HEADER.matcher(column).find()
        && !STATUS_HEADER.matcher(column.strip()).find();
  }

  public static boolean isAmountLike(String column) {
    if (column == null) {
      return false;
    }
    String lower = column.toLowerCase(Locale.ROOT);
    return AMOUNT_TOKENS.stream().anyMatch(lower::contains);
  }
}
