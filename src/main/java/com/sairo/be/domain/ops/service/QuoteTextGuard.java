package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.support.entity.EnterpriseLead;
import com.sairo.be.global.error.FieldErrorCode;
import java.util.Locale;
import java.util.regex.Pattern;

final class QuoteTextGuard {

  private static final Pattern EMAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
  private static final Pattern PHONE =
      Pattern.compile("(?<![0-9])(?:\\+?82[-. ]?)?0\\d{1,2}[-. ]?\\d{3,4}[-. ]?\\d{4}(?![0-9])");
  private static final Pattern RESIDENT_NUMBER =
      Pattern.compile("(?<![0-9])\\d{6}[-\\s]?[1-8]\\d{6}(?![0-9])");
  private static final int MIN_NAME_LENGTH = 2;
  private static final int MIN_PHONE_DIGITS = 7;

  private QuoteTextGuard() {}

  static void require(EnterpriseLead lead, String field, String text) {
    if (text == null || text.isBlank()) {
      return;
    }
    String lower = text.toLowerCase(Locale.ROOT);
    String digits = text.replaceAll("[^0-9]", "");
    boolean leaked =
        EMAIL.matcher(text).find()
            || PHONE.matcher(text).find()
            || RESIDENT_NUMBER.matcher(text).find()
            || containsLeadValue(lower, lead.getContactEmail())
            || containsLeadValue(lower, lead.getContactName())
            || containsLeadPhone(digits, lead.getContactPhone());
    if (leaked) {
      throw OpsQueryParams.invalid(
          field, FieldErrorCode.NOT_ALLOWED, "견적 문구에는 문의자의 연락처나 개인 식별정보를 적을 수 없습니다.");
    }
  }

  private static boolean containsLeadValue(String lowerText, String value) {
    if (value == null) {
      return false;
    }
    String needle = value.strip().toLowerCase(Locale.ROOT);
    return needle.length() >= MIN_NAME_LENGTH && lowerText.contains(needle);
  }

  private static boolean containsLeadPhone(String textDigits, String phone) {
    if (phone == null) {
      return false;
    }
    String needle = phone.replaceAll("[^0-9]", "");
    return needle.length() >= MIN_PHONE_DIGITS && textDigits.contains(needle);
  }
}
