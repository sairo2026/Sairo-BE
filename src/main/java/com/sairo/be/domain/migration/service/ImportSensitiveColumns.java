package com.sairo.be.domain.migration.service;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** 열 제목만으로 저장 제한 정보나 금액 열임을 가려내는 규칙이다. 값 검사는 SensitiveDataDetector가 맡는다. */
public final class ImportSensitiveColumns {

  private static final Pattern SENSITIVE_HEADER =
      Pattern.compile(
          "주민|등록번호|외국인번호|여권|카드|cvc|cvv|비밀번호|패스워드|password|passwd|otp|계좌|resident|ssn",
          Pattern.CASE_INSENSITIVE);

  private static final List<String> AMOUNT_TOKENS =
      List.of(
          "가격", "금액", "보증", "월세", "전세", "매매", "권리", "관리비", "융자", "대출", "시세", "수수료", "잔금", "계약금",
          "중도금", "임대료", "만원", "price", "amount", "deposit", "rent");

  private ImportSensitiveColumns() {}

  public static boolean isSensitiveHeader(String column) {
    return column != null && SENSITIVE_HEADER.matcher(column).find();
  }

  public static boolean isAmountLike(String column) {
    if (column == null) {
      return false;
    }
    String lower = column.toLowerCase(Locale.ROOT);
    return AMOUNT_TOKENS.stream().anyMatch(lower::contains);
  }
}
