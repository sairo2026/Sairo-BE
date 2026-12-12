package com.sairo.be.domain.visit.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 비회원 선택 동의 기능의 플래그와 정보주체 HMAC 키다. 플래그는 기본 꺼짐이고, 키가 비어 있으면 동의 기록·조회는 닫힌 채로 둔다. */
@Profile("!migrate")
@Component
public class GuestConsentSettings {

  private final boolean enabled;
  private final boolean customerEmailGate;
  private final String subjectHmacSecret;

  public GuestConsentSettings(
      @Value("${sairo.privacy.guest-consent.enabled:false}") boolean enabled,
      @Value("${sairo.privacy.guest-consent.customer-email-gate:false}") boolean customerEmailGate,
      @Value("${sairo.privacy.guest-consent.subject-hmac-secret:}") String subjectHmacSecret) {
    this.subjectHmacSecret = subjectHmacSecret == null ? "" : subjectHmacSecret.strip();
    this.enabled = enabled;
    this.customerEmailGate = customerEmailGate;
  }

  public boolean enabled() {
    return enabled;
  }

  public String subjectHmacSecret() {
    return subjectHmacSecret;
  }

  public boolean customerEmailGate() {
    return customerEmailGate;
  }
}
