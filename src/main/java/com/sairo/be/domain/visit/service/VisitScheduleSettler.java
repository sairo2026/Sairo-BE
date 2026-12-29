package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.visit.entity.CoordinationStatus;
import com.sairo.be.domain.visit.entity.RequestStatusSource;
import com.sairo.be.domain.visit.entity.RescheduleTriggerType;
import com.sairo.be.domain.visit.entity.StatusChangeSource;
import com.sairo.be.domain.visit.entity.VisitCandidateProperty;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.repository.ScheduleBusyRepository;
import com.sairo.be.domain.visit.repository.ScheduleBusyRepository.BusyVisit;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository.ApprovalInUse;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository.ItemRow;
import com.sairo.be.domain.visit.repository.VisitCandidatePropertyRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Component
public class VisitScheduleSettler {

  public enum Change {
    CONFIRMED,
    REPLACED,
    SKIPPED,
    RESTORED,
    RESULT_RECORDED
  }

  private static final String REVOKED_REASON = "출입승인이 철회된 방문이 남아 있다.";
  private static final String RECHECK_REASON = "확정한 방문 가운데 다시 정해야 하는 방문이 있다.";
  private static final Set<CoordinationStatus> OPEN =
      Set.of(
          CoordinationStatus.TIME_COLLECTING,
          CoordinationStatus.COORDINATABLE,
          CoordinationStatus.FINAL_CONFIRMATION_REQUIRED,
          CoordinationStatus.APPLYING);

  private final StaffCoordinationPolicy staffPolicy;
  private final VisitCandidatePropertyRepository candidateRepository;
  private final ScheduleItemRepository itemRepository;
  private final ScheduleBusyRepository busyRepository;
  private final FeasibilityContextFactory contextFactory;
  private final ScheduleOutcomeService outcomeService;
  private final ScheduleStateService stateService;
  private final VisitRequestStatusService requestStatusService;
  private final CoordinationStatusService coordinationStatusService;
  private final Clock clock;

  public VisitScheduleSettler(
      StaffCoordinationPolicy staffPolicy,
      VisitCandidatePropertyRepository candidateRepository,
      ScheduleItemRepository itemRepository,
      ScheduleBusyRepository busyRepository,
      FeasibilityContextFactory contextFactory,
      ScheduleOutcomeService outcomeService,
      ScheduleStateService stateService,
      VisitRequestStatusService requestStatusService,
      CoordinationStatusService coordinationStatusService,
      Clock clock) {
    this.staffPolicy = staffPolicy;
    this.candidateRepository = candidateRepository;
    this.itemRepository = itemRepository;
    this.busyRepository = busyRepository;
    this.contextFactory = contextFactory;
    this.outcomeService = outcomeService;
    this.stateService = stateService;
    this.requestStatusService = requestStatusService;
    this.coordinationStatusService = coordinationStatusService;
    this.clock = clock;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void afterConfirm(
      VisitCoordination coordination,
      boolean replaced,
      StatusChangeSource source,
      RequestStatusSource requestSource,
      Long actorMembershipId) {
    if (replaced) {
      recompute(coordination, Change.REPLACED, source, actorMembershipId, "변경 신청 확정");
      return;
    }
    recompute(coordination, Change.CONFIRMED, source, actorMembershipId, "모든 후보 매물이 확정되었다.");
    requestStatusService.reopenIfNoActive(
        coordination, requestSource, actorMembershipId, "확정되지 않은 매물에 새 신청을 받는다.");
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void recompute(
      VisitCoordination coordination,
      Change change,
      StatusChangeSource source,
      Long actorMembershipId,
      String reason) {
    if (staffPolicy.enabled()) {
      refreshTravel(coordination, change == Change.RESTORED);
    }
    if (change == Change.RESTORED) {
      if (coordination.getStatus() == CoordinationStatus.CONFIRMED && !allConfirmed(coordination)) {
        coordinationStatusService.move(
            coordination,
            CoordinationStatus.FINAL_CONFIRMATION_REQUIRED,
            source,
            actorMembershipId,
            reason);
      }
      return;
    }
    if ((staffPolicy.enabled() || change == Change.CONFIRMED)
        && OPEN.contains(coordination.getStatus())
        && allConfirmed(coordination)) {
      advanceToApplying(coordination, source, actorMembershipId, reason);
      conclude(coordination, source, actorMembershipId, reason);
    }
    if (change == Change.CONFIRMED) {
      return;
    }
    outcomeService.settle(coordination, source, actorMembershipId, reason);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void advanceToApplying(
      VisitCoordination coordination,
      StatusChangeSource source,
      Long actorMembershipId,
      String reason) {
    if (coordination.getStatus() == CoordinationStatus.TIME_COLLECTING) {
      coordinationStatusService.move(
          coordination, CoordinationStatus.COORDINATABLE, source, actorMembershipId, reason);
    }
    if (coordination.getStatus() == CoordinationStatus.COORDINATABLE) {
      coordinationStatusService.move(
          coordination,
          CoordinationStatus.FINAL_CONFIRMATION_REQUIRED,
          source,
          actorMembershipId,
          reason);
    }
    if (coordination.getStatus() == CoordinationStatus.FINAL_CONFIRMATION_REQUIRED) {
      coordinationStatusService.move(
          coordination, CoordinationStatus.APPLYING, source, actorMembershipId, reason);
    }
  }

  private void conclude(
      VisitCoordination coordination,
      StatusChangeSource source,
      Long actorMembershipId,
      String reason) {
    List<ApprovalInUse> doubtful =
        itemRepository.approvalsToRecheck(coordination.getId(), clock.instant());
    Optional<Long> revoked =
        doubtful.stream().filter(ApprovalInUse::revoked).map(ApprovalInUse::approvalId).findFirst();
    if (revoked.isPresent()) {
      coordinationStatusService.raiseAccessRevoked(
          coordination, revoked.get(), source, actorMembershipId, REVOKED_REASON);
      return;
    }
    if (doubtful.isEmpty() && !staffPolicy.enabled()) {
      coordinationStatusService.move(
          coordination, CoordinationStatus.CONFIRMED, source, actorMembershipId, reason);
      return;
    }
    List<ItemRow> items = itemRepository.listByCoordination(coordination.getId());
    Set<Long> changedConditions =
        doubtful.stream().map(ApprovalInUse::approvalId).collect(Collectors.toSet());
    boolean conditionBroken =
        !changedConditions.isEmpty()
            && stateService.breaksCondition(coordination, items, changedConditions);
    if (conditionBroken
        || (staffPolicy.enabled()
            && stateService.hasAffected(stateService.states(coordination, items)))) {
      coordinationStatusService.raiseReschedule(
          coordination,
          RescheduleTriggerType.SCHEDULE_CHANGED,
          source,
          actorMembershipId,
          conditionBroken ? ApproverConditionService.IMPACT_REASON : RECHECK_REASON);
      return;
    }
    coordinationStatusService.move(
        coordination, CoordinationStatus.CONFIRMED, source, actorMembershipId, reason);
  }

  private boolean allConfirmed(VisitCoordination coordination) {
    long confirmed = itemRepository.confirmedCandidateCount(coordination.getId());
    return confirmed > 0
        && confirmed
            >= candidateRepository.countByCoordinationIdAndSkippedAtIsNull(coordination.getId());
  }

  private void refreshTravel(VisitCoordination coordination, boolean rejectConflict) {
    Instant now = clock.instant();
    List<VisitCandidateProperty> all =
        candidateRepository.findByCoordinationIdAndSkippedAtIsNullOrderBySortOrderAscIdAsc(
            coordination.getId());
    Map<Long, Integer> travelMinutes = new HashMap<>();
    for (int index = 0; index < all.size() - 1; index++) {
      travelMinutes.put(all.get(index).getId(), all.get(index).getTravelDurationMinutes());
    }
    for (ItemRow item : itemRepository.listByCoordination(coordination.getId())) {
      if (!"SCHEDULED".equals(item.result()) || item.endAt() == null) {
        continue;
      }
      Instant arrival =
          item.endAt()
              .plus(travelMinutes.getOrDefault(item.candidatePropertyId(), 0), ChronoUnit.MINUTES);
      Instant reserved = item.travelEndsAt() == null ? item.endAt() : item.travelEndsAt();
      if (arrival.equals(reserved) || !later(arrival, reserved).isAfter(now)) {
        continue;
      }
      if (arrival.isAfter(reserved)
          && occupied(coordination, item, later(item.endAt(), now), arrival)) {
        if (rejectConflict) {
          throw BusinessException.withDetails(
              ErrorCode.APPROVER_CONDITION_VIOLATED,
              Map.of("violatedRules", List.of(VisitFeasibility.TRAVEL_CONFLICT)));
        }
        continue;
      }
      boolean travels = arrival.isAfter(item.endAt());
      itemRepository.updateTravel(
          item.id(), travels ? item.endAt() : null, travels ? arrival : null);
    }
  }

  private boolean occupied(
      VisitCoordination coordination, ItemRow item, Instant from, Instant arrival) {
    if (!arrival.isAfter(from)) {
      return false;
    }
    List<BusyVisit> busy =
        new ArrayList<>(busyRepository.forManager(coordination.getManagerMembershipId()));
    if (coordination.getCustomerId() != null) {
      busy.addAll(contextFactory.customerBusy(coordination));
    }
    return busy.stream()
        .filter(visit -> !visit.itemId().equals(item.id()))
        .anyMatch(visit -> TimeRules.overlaps(from, arrival, visit.startAt(), visit.endAt()));
  }

  private static Instant later(Instant first, Instant second) {
    return first.isAfter(second) ? first : second;
  }
}
