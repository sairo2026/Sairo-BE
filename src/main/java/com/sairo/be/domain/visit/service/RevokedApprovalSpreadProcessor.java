package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.visit.entity.CoordinationStatus;
import com.sairo.be.domain.visit.entity.StatusChangeSource;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository;
import com.sairo.be.domain.visit.repository.VisitCoordinationRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Component
public class RevokedApprovalSpreadProcessor {

  static final String REASON = "출입 승인이 철회되어 재조율이 필요하다.";

  private final VisitCoordinationRepository coordinationRepository;
  private final ScheduleItemRepository itemRepository;
  private final CoordinationStatusService statusService;
  private final ScheduleOutcomeService outcomeService;
  private final Clock clock;

  public RevokedApprovalSpreadProcessor(
      VisitCoordinationRepository coordinationRepository,
      ScheduleItemRepository itemRepository,
      CoordinationStatusService statusService,
      ScheduleOutcomeService outcomeService,
      Clock clock) {
    this.coordinationRepository = coordinationRepository;
    this.itemRepository = itemRepository;
    this.statusService = statusService;
    this.outcomeService = outcomeService;
    this.clock = clock;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean raise(Long coordinationId) {
    VisitCoordination coordination =
        coordinationRepository.findForUpdateById(coordinationId).orElse(null);
    if (coordination == null || coordination.getStatus() != CoordinationStatus.CONFIRMED) {
      return false;
    }
    Instant now = clock.instant();
    Optional<Long> approvalId = itemRepository.findRevokedApprovalInUse(coordinationId, now);
    if (approvalId.isEmpty()) {
      return false;
    }
    outcomeService.revokeCustomerLink(coordinationId, now);
    statusService.raiseAccessRevoked(
        coordination, approvalId.get(), StatusChangeSource.SYSTEM, null, REASON);
    coordinationRepository.saveAndFlush(coordination);
    return true;
  }
}
