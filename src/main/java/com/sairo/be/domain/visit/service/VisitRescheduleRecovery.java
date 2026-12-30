package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.visit.entity.ConditionStatus;
import com.sairo.be.domain.visit.entity.CoordinationStatus;
import com.sairo.be.domain.visit.entity.RequestStatus;
import com.sairo.be.domain.visit.entity.StatusChangeSource;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.repository.ConfirmedVisitRepository;
import com.sairo.be.domain.visit.repository.PropertyAccessApprovalRepository;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository.ItemRow;
import com.sairo.be.domain.visit.repository.VisitApproverConditionRepository;
import com.sairo.be.domain.visit.repository.VisitCandidatePropertyRepository;
import com.sairo.be.domain.visit.repository.VisitCoordinationRepository;
import com.sairo.be.domain.visit.repository.VisitRequestRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Component
public class VisitRescheduleRecovery {

  private static final String REASON = "영향 방문이 모두 해소되었다.";

  private final VisitScheduleLocks locks;
  private final VisitCoordinationRepository coordinationRepository;
  private final ScheduleItemRepository itemRepository;
  private final VisitRequestRepository requestRepository;
  private final PropertyAccessApprovalRepository approvalRepository;
  private final VisitCandidatePropertyRepository candidateRepository;
  private final VisitApproverConditionRepository conditionRepository;
  private final ConfirmedVisitRepository confirmedVisits;
  private final VisitConfirmationCheck confirmationCheck;
  private final CoordinationStatusService statusService;
  private final Clock clock;
  private final boolean enabled;

  public VisitRescheduleRecovery(
      VisitScheduleLocks locks,
      VisitCoordinationRepository coordinationRepository,
      ScheduleItemRepository itemRepository,
      VisitRequestRepository requestRepository,
      PropertyAccessApprovalRepository approvalRepository,
      VisitCandidatePropertyRepository candidateRepository,
      VisitApproverConditionRepository conditionRepository,
      ConfirmedVisitRepository confirmedVisits,
      VisitConfirmationCheck confirmationCheck,
      CoordinationStatusService statusService,
      Clock clock,
      @Value("${sairo.visit.reschedule-recovery.enabled:false}") boolean enabled) {
    this.locks = locks;
    this.coordinationRepository = coordinationRepository;
    this.itemRepository = itemRepository;
    this.requestRepository = requestRepository;
    this.approvalRepository = approvalRepository;
    this.candidateRepository = candidateRepository;
    this.conditionRepository = conditionRepository;
    this.confirmedVisits = confirmedVisits;
    this.confirmationCheck = confirmationCheck;
    this.statusService = statusService;
    this.clock = clock;
    this.enabled = enabled;
  }

  public boolean enabled() {
    return enabled;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean recover(Long coordinationId) {
    locks.offices(List.of(coordinationId));
    VisitCoordination coordination =
        coordinationRepository.findForUpdateById(coordinationId).orElse(null);
    if (coordination == null || !recover(coordination, StatusChangeSource.SYSTEM, null)) {
      return false;
    }
    coordinationRepository.saveAndFlush(coordination);
    return true;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public boolean recover(
      VisitCoordination coordination, StatusChangeSource source, Long actorMembershipId) {
    if (!enabled || !coordination.isRescheduledByVisitCheck()) {
      return false;
    }
    Instant now = clock.instant();
    List<ItemRow> upcoming =
        itemRepository.listByCoordination(coordination.getId()).stream()
            .filter(item -> "SCHEDULED".equals(item.result()))
            .filter(item -> item.endAt() == null || item.endAt().isAfter(now))
            .toList();
    if (upcoming.isEmpty()) {
      return false;
    }
    List<ItemRow> failed =
        upcoming.stream().filter(item -> !confirmable(coordination, item, now)).toList();
    if (failed.isEmpty()) {
      statusService.move(
          coordination, CoordinationStatus.CONFIRMED, source, actorMembershipId, REASON);
      return true;
    }
    failed.stream()
        .map(ItemRow::confirmedRequestId)
        .filter(Objects::nonNull)
        .forEach(
            requestId ->
                confirmedVisits.recordStillRescheduledNotice(
                    requestId,
                    coordination.getManagerMembershipId(),
                    coordination.getRescheduleRaisedAt()));
    return false;
  }

  private boolean confirmable(VisitCoordination coordination, ItemRow item, Instant now) {
    if (coordination.getCustomerId() == null
        || item.confirmedRequestId() == null
        || item.startAt() == null
        || item.endAt() == null) {
      return false;
    }
    return requestRepository
        .findById(item.confirmedRequestId())
        .filter(request -> request.getStatus() == RequestStatus.CONFIRMED)
        .flatMap(
            request ->
                approvalRepository
                    .findById(request.getApprovalId())
                    .flatMap(
                        approval ->
                            candidateRepository
                                .findById(item.candidatePropertyId())
                                .map(
                                    candidate ->
                                        confirmationCheck.violated(
                                            request,
                                            item.startAt(),
                                            item.endAt(),
                                            approval,
                                            coordination,
                                            candidate,
                                            conditionRepository.findFirstByApprovalIdAndStatus(
                                                approval.getId(), ConditionStatus.ACTIVE),
                                            now,
                                            item.id()))))
        .filter(List::isEmpty)
        .isPresent();
  }
}
