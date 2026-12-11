package com.sairo.be.domain.legal.service;

import com.sairo.be.domain.legal.repository.OfficeSubprocessingConsentRepository;
import com.sairo.be.domain.legal.repository.OfficeSubprocessingConsentRepository.Event;
import com.sairo.be.domain.legal.service.SubprocessingConsentPolicy.Requirement;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 사무소 고객에게 이메일 인증번호를 보내기 전에 대표의 재위탁 동의가 현재 유효한지 서버에서 확인한다. 큐나 지연 발송이 생기면 실제 발송 직전에 다시 호출해야 한다. 게이트
 * 플래그가 꺼져 있으면 통과시키고, 켜져 있으면 동의 기준 문서가 없거나 필수·선택 동의 중 하나라도 없거나 철회됐거나 버전이 다르면 거절한다.
 */
@Profile("!migrate")
@Component
public class OfficeSubprocessingGate {

  private final OfficeSubprocessingConsentRepository repository;
  private final SubprocessingConsentPolicy policy;

  public OfficeSubprocessingGate(
      OfficeSubprocessingConsentRepository repository, SubprocessingConsentPolicy policy) {
    this.repository = repository;
    this.policy = policy;
  }

  public boolean customerEmailAllowed(Long officeId) {
    if (!policy.customerEmailGate()) {
      return true;
    }
    Optional<Requirement> requirement = policy.current();
    if (requirement.isEmpty()) {
      return false;
    }
    return effective(officeId, SubprocessingPurpose.SERVICE_INFRA, requirement.get())
        && effective(officeId, SubprocessingPurpose.CUSTOMER_EMAIL_VERIFICATION, requirement.get());
  }

  public void requireCustomerEmail(Long officeId) {
    if (!customerEmailAllowed(officeId)) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  private boolean effective(Long officeId, SubprocessingPurpose purpose, Requirement requirement) {
    Optional<Event> latest = repository.latest(officeId, purpose.name());
    return latest.isPresent()
        && "CONSENT".equals(latest.get().eventType())
        && requirement.matches(latest.get().noticeVersion(), latest.get().providerListVersion());
  }
}
