package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.support.entity.EnterpriseLead;
import com.sairo.be.global.error.FieldErrorCode;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

final class QuoteTextGuard {

  private static final Pattern EMAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
  private static final Pattern PHONE =
      Pattern.compile("(?<![0-9])0\\d{1,2}[-. )]?\\d{3,4}[-. ]?\\d{4}(?![0-9])");
  private static final Pattern PHONE_COUNTRY_CODE =
      Pattern.compile(
          "(?<![0-9])\\+?82[-. ]?\\(?0?\\)?\\d{1,2}[-. )]?\\d{3,4}[-. ]?\\d{4}(?![0-9])");
  private static final Pattern RESIDENT_NUMBER =
      Pattern.compile("(?<![0-9])\\d{6}[-\\s]?[1-8]\\d{6}(?![0-9])");
  private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cf}\\p{Zs}\\s]+");
  private static final Pattern COMPANY_FORM = Pattern.compile("\\(주\\)|㈜|주식회사|\\(유\\)|유한회사");
  private static final int MIN_NAME_LENGTH = 2;
  private static final int MIN_PHONE_DIGITS = 7;

  private QuoteTextGuard() {}

  static void require(EnterpriseLead lead, String field, String text) {
    if (text == null || text.isBlank()) {
      return;
    }
    String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
    String compact = compact(normalized);
    String digits = normalized.replaceAll("[^0-9]", "");
    boolean leaked =
        EMAIL.matcher(normalized).find()
            || PHONE.matcher(normalized).find()
            || PHONE_COUNTRY_CODE.matcher(normalized).find()
            || RESIDENT_NUMBER.matcher(normalized).find()
            || containsLeadValue(compact, lead.getContactEmail())
            || containsLeadValue(compact, lead.getContactName())
            || containsLeadValue(compact, lead.getCompanyName())
            || containsLeadValue(compact, withoutCompanyForm(lead.getCompanyName()))
            || containsLeadPhone(digits, lead.getContactPhone());
    if (leaked) {
      throw OpsQueryParams.invalid(
          field, FieldErrorCode.NOT_ALLOWED, "견적 문구에는 문의자의 연락처나 개인·회사 식별정보를 적을 수 없습니다.");
    }
  }

  private static String compact(String value) {
    return INVISIBLE
        .matcher(Normalizer.normalize(value, Normalizer.Form.NFKC))
        .replaceAll("")
        .toLowerCase(Locale.ROOT);
  }

  private static String withoutCompanyForm(String company) {
    return company == null ? null : COMPANY_FORM.matcher(company).replaceAll("");
  }

  private static boolean containsLeadValue(String compactText, String value) {
    if (value == null) {
      return false;
    }
    String needle = compact(value);
    return needle.length() >= MIN_NAME_LENGTH && compactText.contains(needle);
  }

  private static boolean containsLeadPhone(String textDigits, String phone) {
    if (phone == null) {
      return false;
    }
    String needle = Normalizer.normalize(phone, Normalizer.Form.NFKC).replaceAll("[^0-9]", "");
    if (needle.length() < MIN_PHONE_DIGITS) {
      return false;
    }
    if (textDigits.contains(needle)) {
      return true;
    }
    return needle.startsWith("0") && textDigits.contains(needle.substring(1));
  }
}
