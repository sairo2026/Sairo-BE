package com.sairo.be.domain.visit.mapper;

import com.sairo.be.domain.property.service.PropertyReferenceService.PropertySummary;
import com.sairo.be.domain.visit.dto.response.VisitCoordinationDetailResponse;
import com.sairo.be.domain.visit.dto.response.VisitCoordinationListResponse;
import com.sairo.be.domain.visit.entity.CoordinationStatus;
import com.sairo.be.domain.visit.entity.VisitCandidateProperty;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.entity.VisitCustomerLink;
import com.sairo.be.domain.visit.entity.VisitCustomerTimeSlot;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository.ItemRow;
import com.sairo.be.domain.visit.repository.VisitCoordinationReadRepository.ListRow;
import com.sairo.be.domain.visit.service.ApproverConditionEvaluator;
import com.sairo.be.domain.visit.service.ScheduleStateService;
import com.sairo.be.domain.visit.service.ScheduleStateService.ItemState;
import com.sairo.be.domain.visit.service.VisitFeasibility;
import com.sairo.be.domain.visit.service.VisitRequestChecker;
import com.sairo.be.domain.visit.service.VisitRequestChecker.Slot;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.TimeRules;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class VisitCoordinationMapper {

  /** 다른 사무소 후보 매물의 신청 허용 표시 값이다. */
  public record CandidateGrant(Long grantId, String state) {}

  private static final String PASSED = "PASSED";
  private static final String FAILED = "FAILED";
  private static final Set<String> CUSTOMER_RULES =
      Set.of(VisitRequestChecker.CUSTOMER_TIME_MISMATCH, VisitRequestChecker.CUSTOMER_CONFLICT);
  private static final Set<String> BROKER_RULES =
      Set.of(VisitFeasibility.BROKER_CONFLICT, VisitFeasibility.DEPUTY_VISIT_LOCKED);
  private static final Set<String> APPROVER_CONDITION_RULES =
      Set.of(
          ApproverConditionEvaluator.CONDITION_EXPIRED,
          VisitRequestChecker.NO_PERMISSION,
          ApproverConditionEvaluator.WINDOW_MISMATCH,
          ApproverConditionEvaluator.MAX_VISITS_PER_DAY,
          ApproverConditionEvaluator.MIN_GAP,
          VisitRequestChecker.MIN_LEAD,
          ApproverConditionEvaluator.SINGLE_VISIT_MAX);
  private static final Set<String> CONFIRMED_VISIT_RULES =
      Set.of(VisitRequestChecker.PROPERTY_CONFLICT);
  private static final Set<String> TRAVEL_RULES = Set.of(VisitFeasibility.TRAVEL_CONFLICT);

  private VisitCoordinationMapper() {}

  public static VisitCoordinationListResponse toList(
      List<ListRow> rows,
      Map<CoordinationStatus, Long> counts,
      Map<Long, List<VisitCandidateProperty>> candidatesByCoordination,
      Map<Long, PropertySummary> properties,
      Map<Long, String> customerNames,
      Map<Long, String> managerNames,
      long officeId,
      PageQuery pageQuery,
      long total,
      Long filteredCustomerId) {
    Map<String, Long> statusCounts = new LinkedHashMap<>();
    for (CoordinationStatus status : CoordinationStatus.values()) {
      statusCounts.put(status.name(), counts.getOrDefault(status, 0L));
    }
    List<VisitCoordinationListResponse.Item> items =
        rows.stream()
            .map(
                row -> {
                  List<VisitCandidateProperty> candidates =
                      candidatesByCoordination.getOrDefault(row.id(), List.of());
                  return new VisitCoordinationListResponse.Item(
                      row.id(),
                      row.customerId(),
                      customerNames.getOrDefault(row.customerId(), ""),
                      candidates.size(),
                      managerNames.getOrDefault(row.managerMembershipId(), ""),
                      row.periodStartDate(),
                      row.periodEndDate(),
                      candidates.stream()
                          .map(
                              candidate ->
                                  new VisitCoordinationListResponse.Candidate(
                                      candidate.getId(),
                                      propertyName(properties, candidate.getPropertyId())))
                          .toList(),
                      row.status().name(),
                      row.managerMembershipId(),
                      TimeRules.toDisplayOffset(row.createdAt()),
                      officeId,
                      TimeRules.toDisplayOffset(row.updatedAt()),
                      row.version());
                })
            .toList();
    return new VisitCoordinationListResponse(
        statusCounts, items, pageQuery.page(), pageQuery.size(), total, filteredCustomerId);
  }

  public static VisitCoordinationDetailResponse toDetail(
      VisitCoordination coordination,
      List<VisitCandidateProperty> candidates,
      Map<Long, PropertySummary> properties,
      Map<Long, String> officeNames,
      VisitCustomerLink link,
      List<VisitCustomerTimeSlot> slots,
      String customerName,
      String managerName,
      List<ItemRow> items,
      long scheduleVersion,
      Map<Long, List<Slot>> applicableSlots,
      Map<Long, ItemState> states,
      List<ScheduleStateService.Alternative> alternatives,
      Map<Long, CandidateGrant> grants,
      Map<Long, Long> approvalIds) {
    java.util.Set<Long> confirmedCandidates = new java.util.HashSet<>();
    for (ItemRow item : items) {
      if (item.confirmedRequestId() != null && item.kept()) {
        confirmedCandidates.add(item.candidatePropertyId());
      }
    }
    return new VisitCoordinationDetailResponse(
        coordination.getId(),
        coordination.getStatus().name(),
        coordination.getCustomerId(),
        customerName,
        coordination.getManagerMembershipId(),
        managerName,
        scheduleVersion > 0 ? scheduleVersion : null,
        link == null ? null : customerLink(link),
        rescheduleAlert(coordination),
        coordination.getPeriodStartDate(),
        coordination.getPeriodEndDate(),
        link == null ? null : TimeRules.toDisplayOffset(link.getRespondedAt()),
        slots.stream()
            .map(
                slot ->
                    new VisitCoordinationDetailResponse.TimeSlot(
                        TimeRules.toDisplayOffset(slot.getStartsAt()),
                        TimeRules.toDisplayOffset(slot.getEndsAt())))
            .toList(),
        candidates.stream()
            .map(
                candidate ->
                    candidate(
                        candidate,
                        properties.get(candidate.getPropertyId()),
                        officeNames.getOrDefault(candidate.getPropertyOfficeId(), ""),
                        grants.get(candidate.getId()),
                        confirmedCandidates.contains(candidate.getId()),
                        applicableSlots.getOrDefault(candidate.getId(), List.of()),
                        approvalIds.get(candidate.getId())))
            .toList(),
        scheduleItems(items, states),
        alternatives(alternatives),
        TimeRules.toDisplayOffset(coordination.getCreatedAt()),
        TimeRules.toDisplayOffset(coordination.getUpdatedAt()),
        coordination.getVersion(),
        coordination.getOfficeId());
  }

  private static VisitCoordinationDetailResponse.CustomerLink customerLink(VisitCustomerLink link) {
    return new VisitCoordinationDetailResponse.CustomerLink(
        link.getId(),
        TimeRules.toDisplayOffset(link.getIssuedAt()),
        TimeRules.toDisplayOffset(link.getExpiresAt()),
        TimeRules.toDisplayOffset(link.getRevokedAt()),
        link.getResponseVersion());
  }

  private static VisitCoordinationDetailResponse.RescheduleAlert rescheduleAlert(
      VisitCoordination coordination) {
    if (coordination.getStatus() != CoordinationStatus.RESCHEDULE_REQUIRED) {
      return null;
    }
    return new VisitCoordinationDetailResponse.RescheduleAlert(
        coordination.getRescheduleTriggerType().name(),
        coordination.getRescheduleReason(),
        TimeRules.toDisplayOffset(coordination.getRescheduleRaisedAt()),
        coordination.getRescheduleApprovalId());
  }

  private static VisitCoordinationDetailResponse.Candidate candidate(
      VisitCandidateProperty candidate,
      PropertySummary property,
      String ownerOfficeName,
      CandidateGrant grant,
      boolean confirmed,
      List<Slot> applicable,
      Long approvalId) {
    boolean crossOffice = candidate.isCrossOffice();
    boolean hideDetail = crossOffice && !confirmed;
    return new VisitCoordinationDetailResponse.Candidate(
        candidate.getId(),
        candidate.getPropertyId(),
        candidate.getSortOrder(),
        property == null ? "" : property.name(),
        property == null ? null : property.address(),
        candidate.getPropertyOfficeId(),
        ownerOfficeName,
        crossOffice,
        crossOffice && grant != null ? grant.grantId() : null,
        crossOffice && grant != null ? grant.state() : null,
        hideDetail || property == null ? null : property.addressDetail(),
        null,
        List.of(),
        applicable.stream()
            .map(
                slot ->
                    new VisitCoordinationDetailResponse.TimeSlot(
                        TimeRules.toDisplayOffset(slot.startsAt()),
                        TimeRules.toDisplayOffset(slot.endsAt())))
            .toList(),
        candidate.getVisitDurationMinutes(),
        candidate.getTravelDurationMinutes(),
        approvalId,
        TimeRules.toDisplayOffset(candidate.getSuggestedStartAt()),
        property != null && property.listingClosed());
  }

  public static List<VisitCoordinationDetailResponse.Alternative> alternatives(
      List<ScheduleStateService.Alternative> alternatives) {
    return alternatives.stream()
        .map(
            alternative ->
                new VisitCoordinationDetailResponse.Alternative(
                    alternative.scheduleItemId(),
                    alternative.candidatePropertyId(),
                    TimeRules.toDisplayOffset(alternative.startAt()),
                    TimeRules.toDisplayOffset(alternative.endAt()),
                    checks(alternative.violatedRules())))
        .toList();
  }

  /** 대안 후보를 검사해 나온 위반 규칙을 다섯 검사 항목으로 나눠 표시한다. */
  private static VisitCoordinationDetailResponse.Checks checks(List<String> violatedRules) {
    return new VisitCoordinationDetailResponse.Checks(
        checkOf(violatedRules, CUSTOMER_RULES),
        checkOf(violatedRules, BROKER_RULES),
        checkOf(violatedRules, APPROVER_CONDITION_RULES),
        checkOf(violatedRules, CONFIRMED_VISIT_RULES),
        checkOf(violatedRules, TRAVEL_RULES));
  }

  private static String checkOf(List<String> violatedRules, Set<String> rules) {
    return violatedRules.stream().anyMatch(rules::contains) ? FAILED : PASSED;
  }

  private static List<VisitCoordinationDetailResponse.ScheduleItem> scheduleItems(
      List<ItemRow> items, Map<Long, ItemState> states) {
    List<ItemRow> kept = items.stream().filter(ItemRow::kept).toList();
    List<VisitCoordinationDetailResponse.ScheduleItem> result = new java.util.ArrayList<>();
    for (ItemRow item : items) {
      Boolean feasible = null;
      if (item.kept() && item.travelEndsAt() != null) {
        int index = kept.indexOf(item);
        if (index >= 0 && index + 1 < kept.size()) {
          feasible = !item.travelEndsAt().isAfter(kept.get(index + 1).startAt());
        }
      }
      ItemState state = states.get(item.id());
      result.add(
          new VisitCoordinationDetailResponse.ScheduleItem(
              item.id(),
              item.candidatePropertyId(),
              TimeRules.toDisplayOffset(item.startAt()),
              TimeRules.toDisplayOffset(item.endAt()),
              item.result(),
              TimeRules.toDisplayOffset(item.resultRecordedAt()),
              item.correctionCount(),
              state == null ? ScheduleStateService.VALID : state.state(),
              feasible));
    }
    return result;
  }

  private static String propertyName(Map<Long, PropertySummary> properties, Long propertyId) {
    PropertySummary property = properties.get(propertyId);
    return property == null ? "" : property.name();
  }
}
