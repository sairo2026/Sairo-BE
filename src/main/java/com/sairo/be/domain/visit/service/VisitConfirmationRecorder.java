package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.office.service.DeputyQuotaService;
import com.sairo.be.domain.property.service.ManagingMemberDirectory;
import com.sairo.be.domain.visit.entity.CoordinationStatus;
import com.sairo.be.domain.visit.entity.RequestNoticeType;
import com.sairo.be.domain.visit.entity.RequestStatus;
import com.sairo.be.domain.visit.entity.RequestStatusSource;
import com.sairo.be.domain.visit.entity.RescheduleTriggerType;
import com.sairo.be.domain.visit.entity.StatusChangeSource;
import com.sairo.be.domain.visit.entity.VisitApproverCondition;
import com.sairo.be.domain.visit.entity.VisitCandidateProperty;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.entity.VisitRequest;
import com.sairo.be.domain.visit.entity.VisitRequestNotice;
import com.sairo.be.domain.visit.repository.ApproverSelectionRepository;
import com.sairo.be.domain.visit.repository.ApproverSelectionRepository.PendingRow;
import com.sairo.be.domain.visit.repository.ScheduleBusyRepository;
import com.sairo.be.domain.visit.repository.ScheduleBusyRepository.BusyVisit;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository.ItemRow;
import com.sairo.be.domain.visit.repository.VisitCandidatePropertyRepository;
import com.sairo.be.domain.visit.repository.VisitCoordinationRepository;
import com.sairo.be.domain.visit.repository.VisitRequestNoticeRepository;
import com.sairo.be.domain.visit.repository.VisitRequestRepository;
import com.sairo.be.domain.visit.service.ConditionSpec.RuleItem;
import com.sairo.be.domain.visit.service.ScheduleStateService.ItemState;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.VisitWorkHooks;
import com.sairo.be.global.support.TimeRules;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Component
public class VisitConfirmationRecorder {

  private static final String RECHECK_REASON = "확정한 방문 가운데 다시 정해야 하는 방문이 있다.";

  private final VisitCandidatePropertyRepository candidateRepository;
  private final VisitCoordinationRepository coordinationRepository;
  private final VisitRequestRepository requestRepository;
  private final VisitRequestNoticeRepository noticeRepository;
  private final ApproverSelectionRepository selectionRepository;
  private final ScheduleItemRepository itemRepository;
  private final ScheduleBusyRepository busyRepository;
  private final ScheduleOutcomeService outcomeService;
  private final ScheduleStateService stateService;
  private final VisitRequestStatusService requestStatusService;
  private final CoordinationStatusService coordinationStatusService;
  private final FeasibilityContextFactory contextFactory;
  private final ManagingMemberDirectory memberDirectory;
  private final DeputyQuotaService deputyQuotaService;
  private final VisitWorkHooks workHooks;

  public VisitConfirmationRecorder(
      VisitCandidatePropertyRepository candidateRepository,
      VisitCoordinationRepository coordinationRepository,
      VisitRequestRepository requestRepository,
      VisitRequestNoticeRepository noticeRepository,
      ApproverSelectionRepository selectionRepository,
      ScheduleItemRepository itemRepository,
      ScheduleBusyRepository busyRepository,
      ScheduleOutcomeService outcomeService,
      ScheduleStateService stateService,
      VisitRequestStatusService requestStatusService,
      CoordinationStatusService coordinationStatusService,
      FeasibilityContextFactory contextFactory,
      ManagingMemberDirectory memberDirectory,
      DeputyQuotaService deputyQuotaService,
      VisitWorkHooks workHooks) {
    this.candidateRepository = candidateRepository;
    this.coordinationRepository = coordinationRepository;
    this.requestRepository = requestRepository;
    this.noticeRepository = noticeRepository;
    this.selectionRepository = selectionRepository;
    this.itemRepository = itemRepository;
    this.busyRepository = busyRepository;
    this.outcomeService = outcomeService;
    this.stateService = stateService;
    this.requestStatusService = requestStatusService;
    this.coordinationStatusService = coordinationStatusService;
    this.contextFactory = contextFactory;
    this.memberDirectory = memberDirectory;
    this.deputyQuotaService = deputyQuotaService;
    this.workHooks = workHooks;
  }

  public boolean deputyLocked(VisitCoordination coordination) {
    return memberDirectory
            .find(coordination.getManagerMembershipId())
            .filter(member -> "DEPUTY".equals(member.role()))
            .isPresent()
        && deputyQuotaService.current(coordination.getOfficeId()).exceeded();
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Long confirmVisit(
      VisitRequest request, VisitCoordination coordination, VisitCandidateProperty candidate) {
    List<VisitCandidateProperty> all =
        candidateRepository.findByCoordinationIdAndSkippedAtIsNullOrderBySortOrderAscIdAsc(
            coordination.getId());
    boolean last = all.get(all.size() - 1).getId().equals(candidate.getId());
    Instant travelStart = last ? null : request.getRequestedEndAt();
    Instant travelEnd =
        last
            ? null
            : request
                .getRequestedEndAt()
                .plus(candidate.getTravelDurationMinutes(), ChronoUnit.MINUTES);
    Long itemId =
        itemRepository.insertConfirmed(
            coordination.getId(),
            coordination.getOfficeId(),
            candidate.getId(),
            request.getRequestedStartAt(),
            request.getRequestedEndAt(),
            candidate.getSortOrder(),
            request.getId(),
            travelStart,
            travelEnd);
    workHooks.scheduleItemConfirmed(itemId);
    return itemId;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public List<Long> closeOverlapping(
      VisitRequest confirmed,
      VisitApproverCondition condition,
      RequestStatusSource source,
      String reason,
      Instant now) {
    ConditionSpec spec = contextFactory.specOf(condition);
    List<PendingRow> targets =
        selectionRepository.pendingOfApproval(confirmed.getApprovalId()).stream()
            .filter(row -> !row.id().equals(confirmed.getId()))
            .filter(row -> blocks(spec, confirmed, row))
            .sorted(Comparator.comparing(PendingRow::coordinationId).thenComparing(PendingRow::id))
            .toList();
    TreeSet<Long> closed = new TreeSet<>();
    for (PendingRow row : targets) {
      VisitCoordination coordination =
          coordinationRepository.findForUpdateById(row.coordinationId()).orElse(null);
      VisitRequest request = requestRepository.findForUpdate(row.id()).orElse(null);
      if (coordination == null || request == null || request.getStatus() != RequestStatus.PENDING) {
        continue;
      }
      requestStatusService.close(
          request, coordination, RequestStatus.TIME_CLOSED, source, null, reason);
      noticeRepository.save(
          VisitRequestNotice.of(
              request.getId(),
              request.getApplicantMembershipId(),
              RequestNoticeType.TIME_CLOSED,
              now));
      closed.add(request.getId());
    }
    return new ArrayList<>(closed);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void settle(
      VisitCoordination coordination,
      boolean change,
      StatusChangeSource source,
      RequestStatusSource requestSource,
      Long actorMembershipId) {
    if (change) {
      outcomeService.settle(coordination, source, actorMembershipId, "변경 신청 확정");
    } else if (allConfirmed(coordination)) {
      conclude(coordination, source, actorMembershipId, "모든 후보 매물이 확정되었다.");
    } else {
      requestStatusService.reopenIfNoActive(
          coordination, requestSource, actorMembershipId, "확정되지 않은 매물에 새 신청을 받는다.");
    }
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void conclude(
      VisitCoordination coordination,
      StatusChangeSource source,
      Long actorMembershipId,
      String reason) {
    List<ItemRow> items = itemRepository.listByCoordination(coordination.getId());
    Map<Long, ItemState> states = stateService.states(coordination, items);
    if (!stateService.hasAffected(states)) {
      coordinationStatusService.move(
          coordination, CoordinationStatus.CONFIRMED, source, actorMembershipId, reason);
      return;
    }
    Optional<Long> revoked = stateService.revokedApproval(items, states);
    if (revoked.isPresent()) {
      coordinationStatusService.raiseAccessRevoked(
          coordination, revoked.get(), source, actorMembershipId, RECHECK_REASON);
    } else {
      coordinationStatusService.raiseReschedule(
          coordination,
          RescheduleTriggerType.SCHEDULE_CHANGED,
          source,
          actorMembershipId,
          RECHECK_REASON);
    }
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void reserveTravel(VisitCoordination coordination, Instant now) {
    List<VisitCandidateProperty> all =
        candidateRepository.findByCoordinationIdAndSkippedAtIsNullOrderBySortOrderAscIdAsc(
            coordination.getId());
    Map<Long, Integer> travelMinutes = new HashMap<>();
    for (VisitCandidateProperty candidate : all.subList(0, all.size() - 1)) {
      travelMinutes.put(candidate.getId(), candidate.getTravelDurationMinutes());
    }
    for (ItemRow item : itemRepository.listByCoordination(coordination.getId())) {
      Integer minutes = travelMinutes.get(item.candidatePropertyId());
      if (minutes == null
          || minutes <= 0
          || !"SCHEDULED".equals(item.result())
          || item.endAt() == null
          || item.travelEndsAt() != null
          || !item.endAt().isAfter(now)) {
        continue;
      }
      Instant arrival = item.endAt().plus(minutes, ChronoUnit.MINUTES);
      List<BusyVisit> busy =
          new ArrayList<>(busyRepository.forManager(coordination.getManagerMembershipId()));
      if (coordination.getCustomerId() != null) {
        busy.addAll(contextFactory.customerBusy(coordination));
      }
      if (busy.stream()
          .filter(visit -> !visit.itemId().equals(item.id()))
          .anyMatch(
              visit -> TimeRules.overlaps(item.endAt(), arrival, visit.startAt(), visit.endAt()))) {
        throw BusinessException.withDetails(
            ErrorCode.APPROVER_CONDITION_VIOLATED,
            Map.of("violatedRules", List.of(VisitFeasibility.TRAVEL_CONFLICT)));
      }
      itemRepository.reserveTravel(item.id(), item.endAt(), arrival);
    }
  }

  public boolean allConfirmed(VisitCoordination coordination) {
    long confirmed = itemRepository.confirmedCandidateCount(coordination.getId());
    return confirmed > 0
        && confirmed
            >= candidateRepository.countByCoordinationIdAndSkippedAtIsNull(coordination.getId());
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void advanceToApplying(
      VisitCoordination coordination, Long actorMembershipId, String reason) {
    if (coordination.getStatus() == CoordinationStatus.TIME_COLLECTING) {
      advance(coordination, CoordinationStatus.COORDINATABLE, actorMembershipId, reason);
    }
    if (coordination.getStatus() == CoordinationStatus.COORDINATABLE) {
      advance(
          coordination, CoordinationStatus.FINAL_CONFIRMATION_REQUIRED, actorMembershipId, reason);
    }
    if (coordination.getStatus() == CoordinationStatus.FINAL_CONFIRMATION_REQUIRED) {
      advance(coordination, CoordinationStatus.APPLYING, actorMembershipId, reason);
    }
  }

  private void advance(
      VisitCoordination coordination,
      CoordinationStatus next,
      Long actorMembershipId,
      String reason) {
    coordinationStatusService.move(
        coordination, next, StatusChangeSource.STAFF, actorMembershipId, reason);
  }

  private static boolean blocks(ConditionSpec spec, VisitRequest confirmed, PendingRow other) {
    Instant start = confirmed.getRequestedStartAt();
    Instant end = confirmed.getRequestedEndAt();
    if (TimeRules.overlaps(start, end, other.startAt(), other.endAt())) {
      return true;
    }
    LocalDate confirmedDate = TimeRules.displayDate(start);
    LocalDate otherDate = TimeRules.displayDate(other.startAt());
    int required =
        zeroIfNull(ApproverConditionEvaluator.effective(spec, otherDate, RuleItem.MIN_GAP));
    if (!confirmedDate.equals(otherDate)) {
      required =
          Math.max(
              required,
              zeroIfNull(
                  ApproverConditionEvaluator.effective(spec, confirmedDate, RuleItem.MIN_GAP)));
    }
    if (required == 0) {
      return false;
    }
    long gap =
        other.startAt().isBefore(start)
            ? Duration.between(other.endAt(), start).toMinutes()
            : Duration.between(end, other.startAt()).toMinutes();
    return gap < required;
  }

  private static int zeroIfNull(Integer value) {
    return value == null ? 0 : value;
  }
}
