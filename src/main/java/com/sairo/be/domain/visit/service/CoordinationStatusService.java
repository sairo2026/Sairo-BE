package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.legal.service.RetentionRuleLookup;
import com.sairo.be.domain.visit.entity.CoordinationStatus;
import com.sairo.be.domain.visit.entity.RescheduleTriggerType;
import com.sairo.be.domain.visit.entity.StatusChangeSource;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.entity.VisitCoordinationStatusHistory;
import com.sairo.be.domain.visit.entity.VisitCustomerLink;
import com.sairo.be.domain.visit.repository.VisitCoordinationStatusHistoryRepository;
import com.sairo.be.domain.visit.repository.VisitCustomerLinkRepository;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class CoordinationStatusService {

  private final VisitCoordinationStatusHistoryRepository historyRepository;
  private final VisitCustomerLinkRepository linkRepository;
  private final RetentionRuleLookup retentionRules;
  private final Clock clock;

  public CoordinationStatusService(
      VisitCoordinationStatusHistoryRepository historyRepository,
      VisitCustomerLinkRepository linkRepository,
      RetentionRuleLookup retentionRules,
      Clock clock) {
    this.historyRepository = historyRepository;
    this.linkRepository = linkRepository;
    this.retentionRules = retentionRules;
    this.clock = clock;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void recordOpening(
      VisitCoordination coordination, StatusChangeSource source, Long actorMembershipId) {
    historyRepository.save(coordination.openingHistory(actorMembershipId, source, clock.instant()));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void recordDirectVisit(
      VisitCoordination coordination, Long actorMembershipId, Instant at) {
    historyRepository.save(coordination.directRecordHistory(actorMembershipId, at));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void raiseReschedule(
      VisitCoordination coordination,
      RescheduleTriggerType trigger,
      StatusChangeSource source,
      Long actorMembershipId,
      String reason) {
    historyRepository.save(
        coordination.raiseReschedule(trigger, reason, source, actorMembershipId, clock.instant()));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void raiseAccessRevoked(
      VisitCoordination coordination,
      Long approvalId,
      StatusChangeSource source,
      Long actorMembershipId,
      String reason) {
    historyRepository.save(
        coordination.raiseReschedule(
            RescheduleTriggerType.ACCESS_REVOKED,
            reason,
            approvalId,
            source,
            actorMembershipId,
            clock.instant()));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void move(
      VisitCoordination coordination,
      CoordinationStatus next,
      StatusChangeSource source,
      Long actorMembershipId,
      String reason) {
    VisitCoordinationStatusHistory history =
        coordination.moveTo(next, source, actorMembershipId, reason, clock.instant());
    historyRepository.save(history);
    if (next == CoordinationStatus.CANCELLED
        || next == CoordinationStatus.VISIT_COMPLETED
        || next == CoordinationStatus.VISIT_INCOMPLETE) {
      shortenLinkRetention(coordination.getId());
    }
  }

  private void shortenLinkRetention(Long coordinationId) {
    retentionRules
        .retentionDays(VisitCustomerLinkService.RETENTION_RULE)
        .ifPresent(
            days -> {
              LocalDate candidate = TimeRules.displayDate(clock.instant()).plusDays(days);
              for (VisitCustomerLink link :
                  linkRepository.findByCoordinationIdOrderByIdDesc(coordinationId)) {
                link.shortenRetention(candidate);
              }
            });
  }
}
