package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.visit.entity.PropertyAccessApproval;
import com.sairo.be.domain.visit.entity.VisitApproverCondition;
import com.sairo.be.domain.visit.entity.VisitCandidateProperty;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.entity.VisitCustomerLink;
import com.sairo.be.domain.visit.repository.ApproverConditionRowRepository;
import com.sairo.be.domain.visit.repository.ConfirmedVisitRepository;
import com.sairo.be.domain.visit.repository.ScheduleBusyRepository;
import com.sairo.be.domain.visit.repository.ScheduleBusyRepository.BusyVisit;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository.ItemRow;
import com.sairo.be.domain.visit.repository.StaffCoordinationRepository;
import com.sairo.be.domain.visit.repository.StaffCoordinationRepository.AvailabilityRow;
import com.sairo.be.domain.visit.repository.VisitCandidatePropertyRepository;
import com.sairo.be.domain.visit.repository.VisitCustomerLinkRepository;
import com.sairo.be.domain.visit.repository.VisitCustomerTimeSlotRepository;
import com.sairo.be.domain.visit.service.VisitFeasibility.Context;
import com.sairo.be.domain.visit.service.VisitFeasibility.OrderBounds;
import com.sairo.be.domain.visit.service.VisitRequestChecker.Slot;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class FeasibilityContextFactory {

  private final ApproverConditionRowRepository rowRepository;
  private final ConfirmedVisitRepository confirmedVisits;
  private final ScheduleBusyRepository busyRepository;
  private final VisitCustomerLinkRepository linkRepository;
  private final VisitCustomerTimeSlotRepository slotRepository;
  private final VisitCandidatePropertyRepository candidateRepository;
  private final ScheduleItemRepository itemRepository;
  private final StaffCoordinationRepository staffRepository;
  private final StaffCoordinationPolicy staffPolicy;

  public FeasibilityContextFactory(
      ApproverConditionRowRepository rowRepository,
      ConfirmedVisitRepository confirmedVisits,
      ScheduleBusyRepository busyRepository,
      VisitCustomerLinkRepository linkRepository,
      VisitCustomerTimeSlotRepository slotRepository,
      VisitCandidatePropertyRepository candidateRepository,
      ScheduleItemRepository itemRepository,
      StaffCoordinationRepository staffRepository,
      StaffCoordinationPolicy staffPolicy) {
    this.rowRepository = rowRepository;
    this.confirmedVisits = confirmedVisits;
    this.busyRepository = busyRepository;
    this.linkRepository = linkRepository;
    this.slotRepository = slotRepository;
    this.candidateRepository = candidateRepository;
    this.itemRepository = itemRepository;
    this.staffRepository = staffRepository;
    this.staffPolicy = staffPolicy;
  }

  public ConditionSpec specOf(VisitApproverCondition condition) {
    return new ConditionSpec(
        condition.getAppliesFrom(),
        condition.getAppliesUntil(),
        condition.getMaxVisitsPerDay(),
        condition.getMinGapMinutes(),
        condition.getMinLeadMinutes(),
        condition.getSingleVisitMaxMinutes(),
        condition.getGroupingPreference(),
        rowRepository.windowsOf(condition.getId()),
        rowRepository.dateRulesOf(condition.getId()));
  }

  public record CustomerTimes(List<Slot> slots, Instant respondedAt, boolean fromStaff) {}

  public List<Slot> customerSlots(Long coordinationId) {
    return customerTimes(
            coordinationId,
            linkRepository.findFirstByCoordinationIdOrderByIdDesc(coordinationId).orElse(null))
        .slots();
  }

  public CustomerTimes customerTimes(Long coordinationId, VisitCustomerLink link) {
    boolean responded = link != null && link.getResponseVersion() > 0;
    if (staffPolicy.enabled()) {
      Optional<AvailabilityRow> recorded =
          staffRepository
              .latestAvailability(coordinationId)
              .filter(row -> heardAfterCustomer(coordinationId, row));
      if (recorded.isPresent()) {
        return new CustomerTimes(
            staffRepository.slotsOf(recorded.get().id()).stream()
                .map(slot -> new Slot(slot.startsAt(), slot.endsAt()))
                .toList(),
            recorded.get().heardAt(),
            true);
      }
    }
    if (!responded) {
      return new CustomerTimes(List.of(), link == null ? null : link.getRespondedAt(), false);
    }
    return new CustomerTimes(
        slotRepository
            .findByCustomerLinkIdAndResponseVersionOrderByStartsAtAscIdAsc(
                link.getId(), link.getResponseVersion())
            .stream()
            .map(slot -> new Slot(slot.getStartsAt(), slot.getEndsAt()))
            .toList(),
        link.getRespondedAt(),
        false);
  }

  private boolean heardAfterCustomer(Long coordinationId, AvailabilityRow row) {
    return linkRepository.findByCoordinationIdOrderByIdDesc(coordinationId).stream()
        .filter(link -> link.getResponseVersion() > 0)
        .map(VisitCustomerLink::getRespondedAt)
        .filter(Objects::nonNull)
        .allMatch(respondedAt -> row.heardAt().isAfter(respondedAt));
  }

  public Set<String> customerLockKeys(VisitCoordination coordination) {
    Set<String> keys = new LinkedHashSet<>();
    for (Long root : customerRoots(coordination)) {
      keys.add(ScheduleLockKeys.customer(coordination.getOfficeId(), root));
    }
    return keys;
  }

  public List<BusyVisit> customerBusy(VisitCoordination coordination) {
    Set<Long> group = new LinkedHashSet<>();
    for (Long root : customerRoots(coordination)) {
      group.addAll(busyRepository.customerGroup(root));
    }
    return busyRepository.forCustomersAndCompanions(group);
  }

  private Set<Long> customerRoots(VisitCoordination coordination) {
    Set<Long> roots = new LinkedHashSet<>();
    roots.add(busyRepository.rootCustomer(coordination.getCustomerId()));
    for (Long companion : staffRepository.companionsOf(coordination.getId())) {
      roots.add(busyRepository.rootCustomer(companion));
    }
    return roots;
  }

  public Context build(
      VisitCoordination coordination,
      VisitCandidateProperty candidate,
      PropertyAccessApproval approval,
      VisitApproverCondition condition,
      Long membershipId) {
    return build(coordination, candidate, approval, condition, membershipId, null);
  }

  public Context build(
      VisitCoordination coordination,
      VisitCandidateProperty candidate,
      PropertyAccessApproval approval,
      VisitApproverCondition condition,
      Long membershipId,
      Long excludedItemId) {
    List<VisitCandidateProperty> all =
        candidateRepository.findByCoordinationIdAndSkippedAtIsNullOrderBySortOrderAscIdAsc(
            coordination.getId());
    boolean last = all.isEmpty() || all.get(all.size() - 1).getId().equals(candidate.getId());
    return new Context(
        specOf(condition),
        approval.getValidFrom(),
        approval.getValidUntil(),
        customerSlots(coordination.getId()),
        confirmedVisits.findByApproval(approval.getId()).stream()
            .filter(visit -> !visit.scheduleItemId().equals(excludedItemId))
            .toList(),
        without(busyRepository.forManager(coordination.getManagerMembershipId()), excludedItemId),
        without(customerBusy(coordination), excludedItemId),
        without(busyRepository.forProperty(candidate.getPropertyId()), excludedItemId),
        coordination.getId(),
        membershipId,
        last ? 0 : candidate.getTravelDurationMinutes(),
        orderBounds(coordination.getId(), all, candidate, excludedItemId));
  }

  /**
   * 같은 조율 건에서 유지되는 다른 방문의 순서와 이동시간을 지키는 범위를 구한다. 유지되는 방문이 없으면 범위가 없다. 확정 방문을 옮길 때는 옮기는
   * 방문(excludedItemId)을 뺀다. 순서는 일정 구성의 방문 순서다. 앞 방문은 저장된 이동 구간 종료(없으면 방문 종료)까지 점유하고, 옮기는 방문은 자기 종료에
   * 다음 방문까지의 이동시간을 더한 시각이 뒤 방문 시작을 넘지 않아야 한다.
   */
  private OrderBounds orderBounds(
      Long coordinationId,
      List<VisitCandidateProperty> all,
      VisitCandidateProperty candidate,
      Long excludedItemId) {
    Map<Long, Integer> position = new HashMap<>();
    for (int index = 0; index < all.size(); index++) {
      position.put(all.get(index).getId(), index);
    }
    Integer own = position.get(candidate.getId());
    if (own == null) {
      return OrderBounds.NONE;
    }
    Instant earliestStart = null;
    Instant nextStart = null;
    for (ItemRow item : itemRepository.listByCoordination(coordinationId)) {
      Integer other = position.get(item.candidatePropertyId());
      if (!item.kept()
          || item.id().equals(excludedItemId)
          || item.startAt() == null
          || item.endAt() == null
          || other == null
          || other.equals(own)) {
        continue;
      }
      if (other < own) {
        Instant free = item.travelEndsAt() == null ? item.endAt() : item.travelEndsAt();
        if (earliestStart == null || free.isAfter(earliestStart)) {
          earliestStart = free;
        }
      } else if (nextStart == null || item.startAt().isBefore(nextStart)) {
        nextStart = item.startAt();
      }
    }
    Instant latestEnd =
        nextStart == null
            ? null
            : nextStart.minus(candidate.getTravelDurationMinutes(), ChronoUnit.MINUTES);
    return new OrderBounds(earliestStart, latestEnd);
  }

  private static List<BusyVisit> without(List<BusyVisit> busy, Long excludedItemId) {
    if (excludedItemId == null) {
      return busy;
    }
    return busy.stream().filter(visit -> !visit.itemId().equals(excludedItemId)).toList();
  }
}
