package com.sairo.be.domain.visit.service;

/** 비회원 고객의 선택 동의 목적이다. 방문 조율 기본 기능은 동의 없이 쓰므로 여기에 없다. */
public enum GuestConsentPurpose {
  CUSTOMER_EMAIL_VERIFICATION("OFFICE_CUSTOMER_EMAIL_ONLY"),
  CUSTOMER_DEFAULT_VISIT_PREFERENCE("NONE");

  private final String providerScope;

  GuestConsentPurpose(String providerScope) {
    this.providerScope = providerScope;
  }

  public String providerScope() {
    return providerScope;
  }
}
