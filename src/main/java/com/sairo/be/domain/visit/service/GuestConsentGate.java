package com.sairo.be.domain.visit.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 고객 이메일 인증번호를 보내기 전에 그 고객의 선택 동의가 지금 유효한지 서버에서 확인한다. 발송 직전에 한 번 더 호출해야 한다. 게이트 플래그가 꺼져 있으면 통과시킨다.
 */
@Profile("!migrate")
@Component
public class GuestConsentGate {

  private final GuestConsentSettings settings;
  private final GuestConsentLedger ledger;

  public GuestConsentGate(GuestConsentSettings settings, GuestConsentLedger ledger) {
    this.settings = settings;
    this.ledger = ledger;
  }

  public boolean customerEmailAllowed(Long officeId, Long customerId) {
    return !settings.customerEmailGate()
        || ledger.state(officeId, customerId, GuestConsentPurpose.CUSTOMER_EMAIL_VERIFICATION)
            == GuestConsentLedger.State.CONSENTED;
  }

  public void requireCustomerEmail(Long officeId, Long customerId) {
    if (!customerEmailAllowed(officeId, customerId)) {
      throw new BusinessException(ErrorCode.GUEST_CONSENT_REQUIRED);
    }
  }
}
