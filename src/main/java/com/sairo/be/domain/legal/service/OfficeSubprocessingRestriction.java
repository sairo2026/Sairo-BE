package com.sairo.be.domain.legal.service;

import com.sairo.be.domain.legal.repository.OfficeSubprocessingConsentRepository;
import com.sairo.be.domain.legal.repository.OfficeSubprocessingConsentRepository.Event;
import com.sairo.be.domain.legal.service.SubprocessingConsentPolicy.Requirement;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 사무소의 고객정보 신규 처리 가능 여부를 확인한다. 출시 가드가 적용되면 승인일과 유예 기간은 현재 필수 동의의 증거가 될 수 없다. */
@Profile("!migrate")
@Component
public class OfficeSubprocessingRestriction implements OfficeConsentRestriction {

  private final OfficeSubprocessingConsentRepository repository;
  private final SubprocessingConsentPolicy policy;
  private final OfficeMembershipLock officeLock;
  private final AdvisoryLock advisoryLock;
  private final Clock clock;

  public OfficeSubprocessingRestriction(
      OfficeSubprocessingConsentRepository repository,
      SubprocessingConsentPolicy policy,
      OfficeMembershipLock officeLock,
      AdvisoryLock advisoryLock,
      Clock clock) {
    this.repository = repository;
    this.policy = policy;
    this.officeLock = officeLock;
    this.advisoryLock = advisoryLock;
    this.clock = clock;
  }

  @Override
  public void requireWriteAllowed(Long officeId, String restrictedKind) {
    if (policy.launchGuard() && TransactionSynchronizationManager.isActualTransactionActive()) {
      officeLock.lockShared(officeId);
      advisoryLock.lockSharedForTransaction(
          OfficeSubprocessingConsentService.consentLockKey(
              officeId, SubprocessingPurpose.SERVICE_INFRA));
    }
    OfficeConsentRestriction.super.requireWriteAllowed(officeId, restrictedKind);
  }

  @Override
  public boolean customerDataWriteBlocked(Long officeId) {
    if (!policy.restrictsCustomerDataWrites()) {
      return policy.launchGuard();
    }
    Optional<Requirement> requirement = policy.current();
    if (policy.launchGuard() && requirement.isEmpty()) {
      return true;
    }
    Optional<Event> latest = repository.latest(officeId, SubprocessingPurpose.SERVICE_INFRA.name());
    return customerDataWriteBlocked(officeId, requirement, latest);
  }

  boolean customerDataWriteBlocked(
      Long officeId, Optional<Requirement> requirement, Optional<Event> latest) {
    if (!policy.restrictsCustomerDataWrites()) {
      return policy.launchGuard();
    }
    if (requirement.isPresent()
        && OfficeSubprocessingConsentService.isEffectiveConsent(latest, requirement.get())) {
      return false;
    }
    if (policy.launchGuard()) {
      return true;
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
