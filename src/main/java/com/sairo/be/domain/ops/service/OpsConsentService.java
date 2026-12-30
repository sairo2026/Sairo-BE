package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.legal.repository.OfficeSubprocessingConsentRepository;
import com.sairo.be.domain.legal.repository.OfficeSubprocessingConsentRepository.Event;
import com.sairo.be.domain.legal.service.OfficeSubprocessingConsentService;
import com.sairo.be.domain.legal.service.SubprocessingConsentPolicy;
import com.sairo.be.domain.legal.service.SubprocessingConsentPolicy.Requirement;
import com.sairo.be.domain.legal.service.SubprocessingPurpose;
import com.sairo.be.domain.ops.dto.response.OpsConsentStatus;
import com.sairo.be.domain.ops.dto.response.OpsConsentStatus.Evidence;
import com.sairo.be.domain.ops.dto.response.OpsConsentStatus.PurposeStatus;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.domain.ops.repository.OpsConsoleQueryRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class OpsConsentService {
  private final OpsConsoleQueryRepository offices;
  private final OfficeSubprocessingConsentRepository ledger;
  private final SubprocessingConsentPolicy policy;
  private final OpsAuditLogRepository audit;
  private final Clock clock;

  public OpsConsentService(
      OpsConsoleQueryRepository offices,
      OfficeSubprocessingConsentRepository ledger,
      SubprocessingConsentPolicy policy,
      OpsAuditLogRepository audit,
      Clock clock) {
    this.offices = offices;
    this.ledger = ledger;
    this.policy = policy;
    this.audit = audit;
    this.clock = clock;
  }

  /** 고지와 두 목적의 이력을 같은 스냅샷에서 읽는다. 감사 저장 실패 시 응답도 실패한다. */
  @Transactional(isolation = Isolation.REPEATABLE_READ)
  public OpsConsentStatus status(OperatorPrincipal operator, long officeId) {
    if (offices.office(officeId).isEmpty()) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    Requirement current =
        policy
            .current()
            .orElseThrow(() -> new BusinessException(ErrorCode.SUBPROCESSING_STATUS_UNAVAILABLE));
    var result =
        new OpsConsentStatus(
            officeId,
            current.notice().version(),
            current.providerList().version(),
            purpose(officeId, SubprocessingPurpose.SERVICE_INFRA, current),
            purpose(officeId, SubprocessingPurpose.CUSTOMER_EMAIL_VERIFICATION, current));
    audit.insert(
        operator.operatorId(),
        "SUBPROCESSING_STATUS_VIEWED",
        "OFFICE",
        officeId,
        "재위탁 동의 상태 조회",
        clock.instant());
    return result;
  }

  private PurposeStatus purpose(long officeId, SubprocessingPurpose purpose, Requirement current) {
    List<Event> events = ledger.lastByType(officeId, purpose.name());
    String state =
        OfficeSubprocessingConsentService.stateOf(
            events.stream().max(Comparator.comparingLong(Event::id)), Optional.of(current));
    return new PurposeStatus(state, evidence(events, "CONSENT"), evidence(events, "WITHDRAWAL"));
  }

  private static Evidence evidence(List<Event> events, String type) {
    return events.stream()
        .filter(event -> type.equals(event.eventType()))
        .map(
            event ->
                new Evidence(
                    TimeRules.toDisplayOffset(event.recordedAt()),
                    event.noticeVersion(),
                    event.providerListVersion()))
        .findFirst()
        .orElse(null);
  }
}
