package com.sairo.be.domain.visit.service;

import com.sairo.be.global.support.HmacSupport;

/** 비회원 선택 동의 체크 항목 문구다. 법률 검토 전 후보이며 확정 문구는 DOCS가 정하면 버전 키를 올려 바꾼다. */
public final class GuestConsentCopy {

  public static final String EMAIL_VERSION = "GUEST-EMAIL-COPY-C1";
  public static final String STATUS = "CANDIDATE_UNAPPROVED";
  public static final String EMAIL_TEXT =
      "방문 조율 사무소가 등록한 내 이메일로 인증번호를 받는 데 동의합니다. (선택) 동의하지 않아도 방문 일정 응답은 할 수 있습니다.";
  public static final String EMAIL_SHA256 = HmacSupport.sha256Hex(EMAIL_VERSION + "|" + EMAIL_TEXT);

  private GuestConsentCopy() {}

  public static String version(GuestConsentPurpose purpose) {
    return switch (purpose) {
      case CUSTOMER_EMAIL_VERIFICATION -> EMAIL_VERSION;
      case CUSTOMER_DEFAULT_VISIT_PREFERENCE -> CustomerPreferenceNotice.VERSION;
    };
  }

  public static String text(GuestConsentPurpose purpose) {
    return switch (purpose) {
      case CUSTOMER_EMAIL_VERIFICATION -> EMAIL_TEXT;
      case CUSTOMER_DEFAULT_VISIT_PREFERENCE -> CustomerPreferenceNotice.TEXT;
    };
  }

  public static String sha256(GuestConsentPurpose purpose) {
    return switch (purpose) {
      case CUSTOMER_EMAIL_VERIFICATION -> EMAIL_SHA256;
      case CUSTOMER_DEFAULT_VISIT_PREFERENCE -> CustomerPreferenceNotice.SHA256;
    };
  }
}
