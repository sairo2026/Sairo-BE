package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.customer.service.CustomerReferenceService;
import com.sairo.be.domain.property.service.ManagingMemberDirectory;
import com.sairo.be.domain.property.service.PropertyReferenceService;
import com.sairo.be.domain.property.service.PropertyReferenceService.PropertySummary;
import com.sairo.be.domain.visit.dto.response.VisitCoordinationDetailResponse;
import com.sairo.be.domain.visit.dto.response.VisitCoordinationListResponse;
import com.sairo.be.domain.visit.entity.ConditionStatus;
import com.sairo.be.domain.visit.entity.CoordinationStatus;
import com.sairo.be.domain.visit.entity.InputSource;
import com.sairo.be.domain.visit.entity.PropertyAccessApproval;
import com.sairo.be.domain.visit.entity.VisitApproverCondition;
import com.sairo.be.domain.visit.entity.VisitCandidateProperty;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.entity.VisitCustomerLink;
import com.sairo.be.domain.visit.mapper.VisitCoordinationMapper;
import com.sairo.be.domain.visit.mapper.VisitCoordinationMapper.ApproverAvailability;
import com.sairo.be.domain.visit.mapper.VisitCoordinationMapper.CandidateGrant;
import com.sairo.be.domain.visit.repository.ApplyGrantRepository;
import com.sairo.be.domain.visit.repository.ApproverConditionRowRepository;
import com.sairo.be.domain.visit.repository.CobrokerageOfferRepository;
import com.sairo.be.domain.visit.repository.PropertyAccessApprovalRepository;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository.ItemRow;
import com.sairo.be.domain.visit.repository.VisitApproverConditionRepository;
import com.sairo.be.domain.visit.repository.VisitCandidatePropertyRepository;
import com.sairo.be.domain.visit.repository.VisitCoordinationReadRepository;
import com.sairo.be.domain.visit.repository.VisitCustomerLinkRepository;
import com.sairo.be.domain.visit.service.ScheduleStateService.ItemState;
import com.sairo.be.domain.visit.service.VisitRequestChecker.Slot;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.port.OfficeDirectory;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
@Transactional(readOnly = true)
public class VisitCoordinationQueryService {

  private final CoordinationAccess access;
  private final VisitCoordinationReadRepository readRepository;
  private final VisitCandidatePropertyRepository candidateRepository;
  private final VisitCustomerLinkRepository linkRepository;
  private final PropertyReferenceService propertyReferences;
  private final CustomerReferenceService customerReferences;
  private final ManagingMemberDirectory memberDirectory;
  private final OfficeDirectory officeDirectory;
  private final ScheduleItemRepository itemRepository;
  private final PropertyAccessApprovalRepository approvalRepository;
  private final VisitApproverConditionRepository conditionRepository;
  private final ApproverConditionRowRepository conditionRowRepository;
  private final FeasibilityContextFactory contextFactory;
  private final ScheduleSlotCalculator slotCalculator;
  private final ScheduleStateService stateService;
  private final ApplyGrantRepository grantRepository;
  private final CobrokerageOfferRepository offerRepository;
  private final CobrokeragePolicy cobrokeragePolicy;
  private final Clock clock;
  private final DeferredCustomerPolicy deferredCustomer;
  private final DirectVisitRecordPolicy directRecord;
  private final StaffCoordinationPolicy staffPolicy;
  private final DirectVisitRecordView directRecordView;

  public VisitCoordinationQueryService(
      CoordinationAccess access,
      VisitCoordinationReadRepository readRepository,
      VisitCandidatePropertyRepository candidateRepository,
      VisitCustomerLinkRepository linkRepository,
      PropertyReferenceService propertyReferences,
      CustomerReferenceService customerReferences,
      ManagingMemberDirectory memberDirectory,
      OfficeDirectory officeDirectory,
      ScheduleItemRepository itemRepository,
      PropertyAccessApprovalRepository approvalRepository,
      VisitApproverConditionRepository conditionRepository,
      ApproverConditionRowRepository conditionRowRepository,
      FeasibilityContextFactory contextFactory,
      ScheduleSlotCalculator slotCalculator,
      ScheduleStateService stateService,
      ApplyGrantRepository grantRepository,
      CobrokerageOfferRepository offerRepository,
      CobrokeragePolicy cobrokeragePolicy,
      Clock clock,
      DeferredCustomerPolicy deferredCustomer,
      DirectVisitRecordPolicy directRecord,
      StaffCoordinationPolicy staffPolicy,
      DirectVisitRecordView directRecordView) {
    this.directRecord = directRecord;
    this.staffPolicy = staffPolicy;
    this.directRecordView = directRecordView;
    this.deferredCustomer = deferredCustomer;
    this.access = access;
    this.readRepository = readRepository;
    this.candidateRepository = candidateRepository;
    this.linkRepository = linkRepository;
    this.propertyReferences = propertyReferences;
    this.customerReferences = customerReferences;
    this.memberDirectory = memberDirectory;
    this.officeDirectory = officeDirectory;
    this.itemRepository = itemRepository;
    this.approvalRepository = approvalRepository;
    this.conditionRepository = conditionRepository;
    this.conditionRowRepository = conditionRowRepository;
    this.contextFactory = contextFactory;
    this.slotCalculator = slotCalculator;
    this.stateService = stateService;
    this.grantRepository = grantRepository;
    this.offerRepository = offerRepository;
    this.cobrokeragePolicy = cobrokeragePolicy;
    this.clock = clock;
  }

  public VisitCoordinationListResponse list(
      StaffPrincipal principal, List<String> statusValues, Long customerId, PageQuery pageQuery) {
    List<CoordinationStatus> statuses = parseStatuses(statusValues);
    Long scope = access.managerScope(principal);
    long officeId = principal.officeId();
    List<VisitCoordinationReadRepository.ListRow> rows =
        readRepository.findPage(
            officeId,
            scope,
            statuses,
            customerId,
            pageQuery.size(),
            (long) pageQuery.page() * pageQuery.size());
    Map<CoordinationStatus, Long> counts = readRepository.statusCounts(officeId, scope);
    long total =
        customerId == null
            ? counts.entrySet().stream()
                .filter(entry -> statuses.isEmpty() || statuses.contains(entry.getKey()))
                .mapToLong(Map.Entry::getValue)
                .sum()
            : readRepository.count(officeId, scope, statuses, customerId);

    List<Long> coordinationIds =
        rows.stream().map(VisitCoordinationReadRepository.ListRow::id).toList();
    Map<Long, List<VisitCoordinationListResponse.Candidate>> candidatesByCoordination =
        new LinkedHashMap<>();
    for (var candidate : readRepository.findCandidates(officeId, coordinationIds)) {
      candidatesByCoordination
          .computeIfAbsent(candidate.coordinationId(), key -> new ArrayList<>())
          .add(
              new VisitCoordinationListResponse.Candidate(
                  candidate.id(), candidate.propertyName()));
    }
    Map<Long, String> managerNames = managerNames(rows);
    return VisitCoordinationMapper.toList(
        rows,
        counts,
        candidatesByCoordination,
        managerNames,
        officeId,
        pageQuery,
        total,
        customerId,
        deferredCustomer.enabled(),
        directRecord.enabled());
  }

  public VisitCoordinationDetailResponse detail(
      StaffPrincipal principal, Long coordinationId, Long changeScheduleItemId) {
    VisitCoordination coordination = access.view(principal, coordinationId);
    List<VisitCandidateProperty> candidates =
        candidateRepository.findByCoordinationIdOrderBySortOrderAscIdAsc(coordinationId);
    Map<Long, PropertySummary> properties =
        propertyReferences.findAll(
            candidates.stream().map(VisitCandidateProperty::getPropertyId).toList());
    Map<Long, String> officeNames = new LinkedHashMap<>();
    for (VisitCandidateProperty candidate : candidates) {
      officeNames.computeIfAbsent(
          candidate.getPropertyOfficeId(),
          key -> officeDirectory.find(key).map(OfficeDirectory.OfficeSummary::name).orElse(""));
    }
    Map<Long, CandidateGrant> grants = new LinkedHashMap<>();
    for (VisitCandidateProperty candidate : candidates) {
      if (candidate.isCrossOffice()) {
        grantRepository
            .latestForCandidate(
                coordination.getOfficeId(),
                principal.membershipId(),
                candidate.getPropertyId(),
                clock.instant())
            .ifPresent(
                grant ->
                    grants.put(candidate.getId(), new CandidateGrant(grant.id(), grant.state())));
      }
    }
    Map<Long, ApproverAvailability> availabilities =
        approverAvailabilities(coordination, candidates);
    Optional<VisitCustomerLink> link =
        linkRepository.findFirstByCoordinationIdOrderByIdDesc(coordinationId);
    List<ItemRow> items = itemRepository.listByCoordination(coordinationId);
    Map<Long, List<Slot>> applicable;
    if (changeScheduleItemId != null) {
      ItemRow target =
          items.stream()
              .filter(item -> item.id().equals(changeScheduleItemId))
              .findFirst()
              .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
      applicable = new LinkedHashMap<>();
      if ("SCHEDULED".equals(target.result())) {
        applicable.put(
            target.candidatePropertyId(), stateService.changeSlots(coordination, target));
      }
    } else {
      applicable = applicableSlots(coordination, candidates, items);
    }
    Map<Long, ItemState> states = stateService.states(coordination, items);
    List<ScheduleStateService.Alternative> alternatives =
        coordination.getStatus() == CoordinationStatus.RESCHEDULE_REQUIRED
                || stateService.hasAffected(states)
            ? stateService.plan(coordination, items, states).alternatives()
            : List.of();
    String customerName =
        coordination.getCustomerId() == null
            ? ""
            : customerReferences
                .names(List.of(coordination.getCustomerId()))
                .getOrDefault(coordination.getCustomerId(), "");
    String managerName =
        memberDirectory
            .find(coordination.getManagerMembershipId())
            .map(ManagingMemberDirectory.ManagingMember::displayName)
            .orElse("");
    return VisitCoordinationMapper.toDetail(
        coordination,
        candidates,
        properties,
        officeNames,
        link.orElse(null),
        contextFactory.customerTimes(coordinationId, link.orElse(null)),
        customerName,
        managerName,
        items,
        itemRepository.scheduleVersion(coordinationId),
        applicable,
        states,
        alternatives,
        grants,
        candidates.stream().noneMatch(VisitCandidateProperty::isCrossOffice)
            ? Set.of()
            : offerRepository.addressDetailSharedRequests(
                items.stream()
                    .filter(ItemRow::kept)
                    .map(ItemRow::confirmedRequestId)
                    .filter(Objects::nonNull)
                    .toList(),
                cobrokeragePolicy.acceptanceRequired(),
                principal,
                clock.instant()),
        availabilities,
        directRecordView.of(coordination));
  }

  private Map<Long, ApproverAvailability> approverAvailabilities(
      VisitCoordination coordination, List<VisitCandidateProperty> candidates) {
    List<VisitCandidateProperty> own =
        candidates.stream().filter(candidate -> !candidate.isCrossOffice()).toList();
    Map<Long, ApproverAvailability> result = new LinkedHashMap<>();
    if (own.isEmpty()) {
      return result;
    }
    Instant now = clock.instant();
    Instant periodEnd = TimeRules.endOfDisplayDayExclusive(coordination.getPeriodEndDate());
    List<PropertyAccessApproval> approvals =
        approvalRepository.findOpenPrimariesOf(
            own.stream().map(VisitCandidateProperty::getPropertyId).toList(),
            now,
            periodEnd.isAfter(now) ? periodEnd : now);
    Map<Long, VisitApproverCondition> conditions = new LinkedHashMap<>();
    if (staffPolicy.enabled() && !coordination.getStatus().isFinished() && !approvals.isEmpty()) {
      for (VisitApproverCondition condition :
          conditionRepository.findByApprovalIdInAndStatus(
              approvals.stream().map(PropertyAccessApproval::getId).toList(),
              ConditionStatus.ACTIVE)) {
        conditions.put(condition.getApprovalId(), condition);
      }
    }
    Map<Long, List<ConditionSpec.Window>> windows =
        conditionRowRepository.windowsOfAll(
            conditions.values().stream().map(VisitApproverCondition::getId).toList());
    for (VisitCandidateProperty candidate : own) {
      Long approvalId = null;
      Instant respondedAt = null;
      List<Slot> slots = new ArrayList<>();
      for (PropertyAccessApproval approval : approvals) {
        if (!approval.getPropertyId().equals(candidate.getPropertyId())) {
          continue;
        }
        if (approvalId == null && !approval.getValidFrom().isAfter(now)) {
          approvalId = approval.getId();
        }
        VisitApproverCondition condition = conditions.get(approval.getId());
        if (condition == null) {
          continue;
        }
        if (condition.getSource() == InputSource.DIRECT
            && (respondedAt == null || condition.getRegisteredAt().isAfter(respondedAt))) {
          respondedAt = condition.getRegisteredAt();
        }
        slots.addAll(
            openSlots(
                coordination,
                approval,
                condition,
                windows.getOrDefault(condition.getId(), List.of()),
                now));
      }
      result.put(
          candidate.getId(),
          new ApproverAvailability(
              approvalId, respondedAt, ScheduleSlotCalculator.mergedSlots(slots)));
    }
    return result;
  }

  private static List<Slot> openSlots(
      VisitCoordination coordination,
      PropertyAccessApproval approval,
      VisitApproverCondition condition,
      List<ConditionSpec.Window> windows,
      Instant now) {
    ConditionSpec spec =
        new ConditionSpec(
            condition.getAppliesFrom(),
            condition.getAppliesUntil(),
            condition.getMaxVisitsPerDay(),
            condition.getMinGapMinutes(),
            condition.getMinLeadMinutes(),
            condition.getSingleVisitMaxMinutes(),
            condition.getGroupingPreference(),
            windows,
            List.of());
    return ApproverConditionEvaluator.openSlots(
        spec,
        coordination.getPeriodStartDate(),
        coordination.getPeriodEndDate(),
        approval.getValidFrom().isAfter(now) ? approval.getValidFrom() : now,
        approval.getValidUntil());
  }

  private Map<Long, List<Slot>> applicableSlots(
      VisitCoordination coordination,
      List<VisitCandidateProperty> candidates,
      List<ItemRow> items) {
    Map<Long, List<Slot>> result = new LinkedHashMap<>();
    CoordinationStatus status = coordination.getStatus();
    if (status != CoordinationStatus.FINAL_CONFIRMATION_REQUIRED
        && status != CoordinationStatus.APPLYING) {
      return result;
    }
    Instant now = clock.instant();
    Set<Long> confirmed = new LinkedHashSet<>();
    for (ItemRow item : items) {
      if (item.kept()) {
        confirmed.add(item.candidatePropertyId());
      }
    }
    for (VisitCandidateProperty candidate : candidates) {
      if (confirmed.contains(candidate.getId()) || candidate.isSkipped()) {
        continue;
      }
      Optional<PropertyAccessApproval> approval =
          approvalRepository.findUsablePrimaries(candidate.getPropertyId(), now).stream()
              .findFirst();
      Optional<VisitApproverCondition> condition =
          approval.flatMap(
              found ->
                  conditionRepository.findFirstByApprovalIdAndStatus(
                      found.getId(), ConditionStatus.ACTIVE));
      if (condition.isEmpty() || !now.isBefore(condition.get().getAppliesUntil())) {
        continue;
      }
      List<Slot> slots =
          slotCalculator.applicable(
              contextFactory.build(
                  coordination,
                  candidate,
                  approval.get(),
                  condition.get(),
                  coordination.getManagerMembershipId()),
              candidate.getVisitDurationMinutes(),
              now,
              now);
      if (!slots.isEmpty()) {
        result.put(candidate.getId(), slots);
      }
    }
    return result;
  }

  private Map<Long, String> managerNames(List<VisitCoordinationReadRepository.ListRow> rows) {
    Map<Long, String> names = new LinkedHashMap<>();
    for (VisitCoordinationReadRepository.ListRow row : rows) {
      names.computeIfAbsent(
          row.managerMembershipId(),
          key ->
              memberDirectory
                  .find(key)
                  .map(ManagingMemberDirectory.ManagingMember::displayName)
                  .orElse(""));
    }
    return names;
  }

  private static List<CoordinationStatus> parseStatuses(List<String> values) {
    if (values == null || values.isEmpty()) {
      return List.of();
    }
    List<CoordinationStatus> statuses = new ArrayList<>();
    for (String value : values) {
      try {
        statuses.add(CoordinationStatus.valueOf(value));
      } catch (IllegalArgumentException e) {
        throw BusinessException.withFieldErrors(
            ErrorCode.INVALID_REQUEST,
            List.of(new FieldErrorItem("status", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 상태 값입니다.")));
      }
    }
    return statuses;
  }
}
