package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.legal.service.SubprocessingConsentPolicy;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 고객 이메일 인증번호를 보내기 전에 그 고객의 선택 동의가 지금 유효한지 서버에서 확인한다. 발송 직전에 한 번 더 호출해야 한다. 출시 가드가 꺼진 개발·시험·데모
 * 구성에서는 게이트 플래그가 꺼져 있으면 통과시키고, 출시 가드가 켜진 구성에서는 선택 동의 기능과 게이트 플래그가 모두 켜져 있지 않으면 거절한다.
 */
@Profile("!migrate")
@Component
public class GuestConsentGate {

  private final GuestConsentSettings settings;
  private final GuestConsentLedger ledger;
  private final SubprocessingConsentPolicy policy;

  public GuestConsentGate(
      GuestConsentSettings settings, GuestConsentLedger ledger, SubprocessingConsentPolicy policy) {
    this.settings = settings;
    this.ledger = ledger;
    this.policy = policy;
  }

  public boolean customerEmailAllowed(Long officeId, Long customerId) {
    if (gateClosedByLaunchGuard()) {
      return false;
    }
    return !settings.customerEmailGate()
        || ledger.state(officeId, customerId, GuestConsentPurpose.CUSTOMER_EMAIL_VERIFICATION)
            == GuestConsentLedger.State.CONSENTED;
  }

  public void requireCustomerEmail(Long officeId, Long customerId) {
    if (gateClosedByLaunchGuard()) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    if (!customerEmailAllowed(officeId, customerId)) {
      throw new BusinessException(ErrorCode.GUEST_CONSENT_REQUIRED);
    }
  }

  public void requireCustomerEmail(Long officeId, Long customerId, List<Long> people) {
    if (gateClosedByLaunchGuard()) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    if (settings.customerEmailGate()
        && ledger.emailState(officeId, customerId, people) != GuestConsentLedger.State.CONSENTED) {
      throw new BusinessException(ErrorCode.GUEST_CONSENT_REQUIRED);
    }
  }

  private boolean gateClosedByLaunchGuard() {
    return policy.launchGuard() && !(settings.enabled() && settings.customerEmailGate());
  }
}
