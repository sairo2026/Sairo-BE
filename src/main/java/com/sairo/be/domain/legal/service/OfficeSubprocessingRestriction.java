package com.sairo.be.domain.legal.service;

import com.sairo.be.domain.legal.repository.OfficeSubprocessingConsentRepository;
import com.sairo.be.domain.legal.repository.OfficeSubprocessingConsentRepository.Event;
import com.sairo.be.domain.legal.service.SubprocessingConsentPolicy.Requirement;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 재위탁 필수 동의가 없는 사무소의 고객 개인정보 신규 저장·수정을 막을지 판정한다. 재위탁 동의 기능과 제한
 * 정책(RESTRICT_NEW_CUSTOMER_DATA_WRITES)이 모두 켜져 있을 때만 동작하고, 동의 기준 문서가 없으면 막지 않는다. 필수 동의를 철회한 사무소는 이행
 * 기간 중에도 즉시 막는다. 시행일 이후 심사 승인된 신규 사무소는 동의 전까지 막고(심사 승인 시각은 사무소 등록 심사 기록의 처리 일시이며, 승인 기록이 없으면 신규로 보지
 * 않는다), 그 밖의 사무소는 이행 기간 종료일 다음 날부터 막는다.
 */
@Profile("!migrate")
@Component
public class OfficeSubprocessingRestriction implements OfficeConsentRestriction {

  private final OfficeSubprocessingConsentRepository repository;
  private final SubprocessingConsentPolicy policy;
  private final Clock clock;

  public OfficeSubprocessingRestriction(
      OfficeSubprocessingConsentRepository repository,
      SubprocessingConsentPolicy policy,
      Clock clock) {
    this.repository = repository;
    this.policy = policy;
    this.clock = clock;
  }

  @Override
  public boolean customerDataWriteBlocked(Long officeId) {
    if (!policy.restrictsCustomerDataWrites()) {
      return false;
    }
    Optional<Requirement> requirement = policy.current();
    if (requirement.isEmpty()) {
      return false;
    }
    Optional<Event> latest = repository.latest(officeId, SubprocessingPurpose.SERVICE_INFRA.name());
    if (OfficeSubprocessingConsentService.isEffectiveConsent(latest, requirement.get())) {
      return false;
    }
    if (latest.isPresent() && "WITHDRAWAL".equals(latest.get().eventType())) {
      return true;
    }
    LocalDate today = TimeRules.displayDate(clock.instant());
    Optional<LocalDate> effectiveOn = policy.effectiveOn();
    if (effectiveOn.isPresent()
        && repository
            .officeApprovedDate(officeId)
            .map(approved -> !approved.isBefore(effectiveOn.get()))
            .orElse(false)) {
      return true;
    }
    return policy.graceEndsOn().map(end -> today.isAfter(end)).orElse(false);
  }
}
