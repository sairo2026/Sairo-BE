package com.sairo.be.domain.customer.service;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class CustomerTextConsent {

  private static final Pattern EMAIL =
      Pattern.compile(
          "(?<![A-Z0-9.!#$%&'*+/=?^_`{|}~-])[A-Z0-9.!#$%&'*+/=?^_`{|}~-]{1,64}"
              + "@[A-Z0-9-]{1,63}(?:\\.[A-Z0-9-]{1,63}){0,124}\\.[A-Z]{2,63}(?![A-Z0-9-])",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern KOREAN_PHONE =
      Pattern.compile(
          "(?<![0-9])\\(?(?:\\+?82[.\\h-]?(?:\\(0\\)[.\\h-]?)?\\(?0?|0)"
              + "(1[016789]|2|3[1-3]|4[1-4]|5[1-5]|6[1-4]|[678]0|50[2-8])\\)?"
              + "[.\\h-]?([0-9]{3,4})[.\\h-]?([0-9]{4})(?![0-9])");
  private static final IdentifierCounts NONE = new IdentifierCounts(0, 0, 0);

  private CustomerTextConsent() {}

  /** 같은 유형의 기존 값을 정정하거나 제거할 수 있으나, 구별되는 값의 수를 늘릴 수는 없다. */
  static boolean addsIdentifier(String previous, String next) {
    if (next == null || next.isBlank() || next.equals(previous)) {
      return false;
    }
    IdentifierCounts before = countIdentifiers(previous);
    IdentifierCounts after = countIdentifiers(next);
    return after.emails() > before.emails()
        || after.phones() > before.phones()
        || after.residentNumbers() > before.residentNumbers();
  }

  private static IdentifierCounts countIdentifiers(String text) {
    if (text == null || text.isBlank()) {
      return NONE;
    }
    String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
    Matcher email = EMAIL.matcher(normalized);
    long emails =
        email.results().map(match -> match.group().toLowerCase(Locale.ROOT)).distinct().count();
    String withoutEmails = email.replaceAll(" ");
    Matcher phone = KOREAN_PHONE.matcher(withoutEmails);
    Set<String> phones = new HashSet<>();
    while (phone.find()) {
      phones.add("0" + phone.group(1) + phone.group(2) + phone.group(3));
    }
    return new IdentifierCounts(
        emails, phones.size(), SensitiveDataDetector.countDistinctIdentityNumbers(withoutEmails));
  }

  private record IdentifierCounts(long emails, int phones, long residentNumbers) {}
}
