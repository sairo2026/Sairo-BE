package com.sairo.be.domain.visit.service;

import com.sairo.be.global.support.HmacSupport;

/** 비회원 선택 동의 체크 항목 문구다. 내부 확정 문구이며 외부 법률 검토 완료를 뜻하지 않는다. 문구가 바뀌면 버전 키를 올린다. */
public final class GuestConsentCopy {

  public static final String EMAIL_VERSION = "GUEST-EMAIL-COPY-C1";
  public static final String STATUS = "INTERNAL_CONFIRMED";
  public static final String EMAIL_TEXT =
      "방문 조율 사무소가 등록한 내 이메일로 인증번호를 받는 데 동의합니다. (선택) 동의하지 않아도 방문 일정 응답은 할 수 있습니다.";
  public static final String EMAIL_SHA256 = HmacSupport.sha256Hex(EMAIL_VERSION + "|" + EMAIL_TEXT);
  public static final String PREFERENCE_VERSION = "GUEST-PREF-COPY-C1";
  public static final String PREFERENCE_TEXT = "자주 쓰는 방문 시간과 조건을 저장해 다음 방문 조율에 불러오는 데 동의합니다(선택).";
  public static final String PREFERENCE_SHA256 =
      HmacSupport.sha256Hex(PREFERENCE_VERSION + "|" + PREFERENCE_TEXT);

  private GuestConsentCopy() {}

  public static String version(GuestConsentPurpose purpose) {
    return switch (purpose) {
      case CUSTOMER_EMAIL_VERIFICATION -> EMAIL_VERSION;
      case CUSTOMER_DEFAULT_VISIT_PREFERENCE -> PREFERENCE_VERSION;
    };
  }

  public static String text(GuestConsentPurpose purpose) {
    return switch (purpose) {
      case CUSTOMER_EMAIL_VERIFICATION -> EMAIL_TEXT;
      case CUSTOMER_DEFAULT_VISIT_PREFERENCE -> PREFERENCE_TEXT;
    };
  }

  public static String sha256(GuestConsentPurpose purpose) {
    return switch (purpose) {
      case CUSTOMER_EMAIL_VERIFICATION -> EMAIL_SHA256;
      case CUSTOMER_DEFAULT_VISIT_PREFERENCE -> PREFERENCE_SHA256;
    };
  }
}
