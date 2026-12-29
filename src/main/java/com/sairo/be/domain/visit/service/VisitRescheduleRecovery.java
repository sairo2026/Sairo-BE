package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.visit.entity.CoordinationStatus;
import com.sairo.be.domain.visit.entity.StatusChangeSource;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.repository.VisitCoordinationRepository;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Component
public class VisitRescheduleRecovery {

  private static final String REASON = "영향 방문의 시간이 지났다.";

  private final VisitScheduleLocks locks;
  private final VisitCoordinationRepository coordinationRepository;
  private final ScheduleOutcomeService outcomeService;

  public VisitRescheduleRecovery(
      VisitScheduleLocks locks,
      VisitCoordinationRepository coordinationRepository,
      ScheduleOutcomeService outcomeService) {
    this.locks = locks;
    this.coordinationRepository = coordinationRepository;
    this.outcomeService = outcomeService;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean recover(Long coordinationId) {
    locks.offices(List.of(coordinationId));
    VisitCoordination coordination =
        coordinationRepository.findForUpdateById(coordinationId).orElse(null);
    if (coordination == null || !coordination.isRescheduledByVisitCheck()) {
      return false;
    }
    outcomeService.settle(coordination, StatusChangeSource.SYSTEM, null, REASON);
    coordinationRepository.saveAndFlush(coordination);
    return coordination.getStatus() != CoordinationStatus.RESCHEDULE_REQUIRED;
  }
}
