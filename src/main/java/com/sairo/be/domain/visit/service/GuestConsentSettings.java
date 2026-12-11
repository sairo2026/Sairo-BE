package com.sairo.be.domain.visit.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 비회원 선택 동의 기능의 플래그다. 둘 다 기본은 꺼짐이다. */
@Profile("!migrate")
@Component
public class GuestConsentSettings {

  private final boolean enabled;
  private final boolean customerEmailGate;

  public GuestConsentSettings(
      @Value("${sairo.privacy.guest-consent.enabled:false}") boolean enabled,
      @Value("${sairo.privacy.guest-consent.customer-email-gate:false}")
          boolean customerEmailGate) {
    this.enabled = enabled;
    this.customerEmailGate = customerEmailGate;
  }

  public boolean enabled() {
    return enabled;
  }

  public boolean customerEmailGate() {
    return customerEmailGate;
  }
}
