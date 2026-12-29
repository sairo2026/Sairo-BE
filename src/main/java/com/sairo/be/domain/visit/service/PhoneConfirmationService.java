package com.sairo.be.domain.visit.service;

import static com.sairo.be.global.port.OfficeConsentRestriction.CUSTOMER_DATA_SAVE;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.property.service.PropertyReferenceService;
import com.sairo.be.domain.property.service.PropertyReferenceService.PropertySummary;
import com.sairo.be.domain.visit.dto.response.StaffCoordinationResponses.PhoneConfirmationResponse;
import com.sairo.be.domain.visit.entity.ConditionStatus;
import com.sairo.be.domain.visit.entity.CoordinationStatus;
import com.sairo.be.domain.visit.entity.PropertyAccessApproval;
import com.sairo.be.domain.visit.entity.RequestStatus;
import com.sairo.be.domain.visit.entity.RequestStatusSource;
import com.sairo.be.domain.visit.entity.StatusChangeSource;
import com.sairo.be.domain.visit.entity.VisitApproverCondition;
import com.sairo.be.domain.visit.entity.VisitCandidateProperty;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.entity.VisitRequest;
import com.sairo.be.domain.visit.repository.PropertyAccessApprovalRepository;
import com.sairo.be.domain.visit.repository.ScheduleResultRepository;
import com.sairo.be.domain.visit.repository.ScheduleResultRepository.ItemHead;
import com.sairo.be.domain.visit.repository.StaffCoordinationRepository;
import com.sairo.be.domain.visit.repository.StaffCoordinationRepository.ConfirmationInsert;
import com.sairo.be.domain.visit.repository.VisitApproverConditionRepository;
import com.sairo.be.domain.visit.repository.VisitCandidatePropertyRepository;
import com.sairo.be.domain.visit.repository.VisitCoordinationRepository;
import com.sairo.be.domain.visit.repository.VisitRequestRepository;
import com.sairo.be.domain.visit.repository.VisitRequestStatusHistoryRepository;
import com.sairo.be.domain.visit.service.VisitRequestChecker.Slot;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.TimeRules;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class PhoneConfirmationService {

  static final Duration CONSENT_PAST_LIMIT = Duration.ofDays(7);
  static final Duration START_GRACE = Duration.ofMinutes(5);
  static final Duration LONGEST_VISIT = Duration.ofHours(4);
  private static final Set<String> KEYS =
      Set.of(
          "candidatePropertyId",
          "startAt",
          "endAt",
          "recordKind",
          "approverConsentMethod",
          "approverConsentedAt",
          "customerConsentMethod",
          "customerConsentedAt",
          "outsideApprovedTime",
          "replacesScheduleItemId",
          "memo");
  private static final Set<String> KINDS = Set.of("EMERGENCY", "WALK_IN", "PHONE_AGREED");
  private static final Set<String> APPROVER_EXCEPTIONS =
      Set.of(
          ApproverConditionEvaluator.WINDOW_MISMATCH,
          ApproverConditionEvaluator.SINGLE_VISIT_MAX,
          VisitRequestChecker.MIN_LEAD);
  private static final Set<CoordinationStatus> OPEN =
      Set.of(
          CoordinationStatus.TIME_COLLECTING,
          CoordinationStatus.COORDINATABLE,
          CoordinationStatus.FINAL_CONFIRMATION_REQUIRED,
          CoordinationStatus.APPLYING);
  private static final String REASON = "전화 합의 확정";

  private final StaffCoordinationPolicy policy;
  private final CoordinationAccess access;
  private final IdempotentRequests idempotentRequests;
  private final VisitCandidatePropertyRepository candidateRepository;
  private final VisitCoordinationRepository coordinationRepository;
  private final PropertyReferenceService propertyReferences;
  private final PropertyAccessApprovalRepository approvalRepository;
  private final VisitApproverConditionRepository conditionRepository;
  private final VisitRequestRepository requestRepository;
  private final VisitRequestStatusHistoryRepository historyRepository;
  private final ScheduleResultRepository resultRepository;
  private final ScheduleOutcomeService outcomeService;
  private final StaffCoordinationRepository staffRepository;
  private final FeasibilityContextFactory contextFactory;
  private final VisitConfirmationRecorder recorder;
  private final AdvisoryLock advisoryLock;
  private final OfficeConsentRestriction consentRestriction;
  private final VisitIntentResolver intentResolver;
  private final EntityManager entityManager;
  private final Clock clock;

  public PhoneConfirmationService(
      StaffCoordinationPolicy policy,
      CoordinationAccess access,
      IdempotentRequests idempotentRequests,
      VisitCandidatePropertyRepository candidateRepository,
      VisitCoordinationRepository coordinationRepository,
      PropertyReferenceService propertyReferences,
      PropertyAccessApprovalRepository approvalRepository,
      VisitApproverConditionRepository conditionRepository,
      VisitRequestRepository requestRepository,
      VisitRequestStatusHistoryRepository historyRepository,
      ScheduleResultRepository resultRepository,
      ScheduleOutcomeService outcomeService,
      StaffCoordinationRepository staffRepository,
      FeasibilityContextFactory contextFactory,
      VisitConfirmationRecorder recorder,
      AdvisoryLock advisoryLock,
      OfficeConsentRestriction consentRestriction,
      VisitIntentResolver intentResolver,
      EntityManager entityManager,
      Clock clock) {
    this.policy = policy;
    this.access = access;
    this.idempotentRequests = idempotentRequests;
    this.candidateRepository = candidateRepository;
    this.coordinationRepository = coordinationRepository;
    this.propertyReferences = propertyReferences;
    this.approvalRepository = approvalRepository;
    this.conditionRepository = conditionRepository;
    this.requestRepository = requestRepository;
    this.historyRepository = historyRepository;
    this.resultRepository = resultRepository;
    this.outcomeService = outcomeService;
    this.staffRepository = staffRepository;
    this.contextFactory = contextFactory;
    this.recorder = recorder;
    this.advisoryLock = advisoryLock;
    this.consentRestriction = consentRestriction;
    this.intentResolver = intentResolver;
    this.entityManager = entityManager;
    this.clock = clock;
  }

  private record Input(
      Long candidateId,
      Instant start,
      Instant end,
      String kind,
      String approverMethod,
      Instant approverConsentedAt,
      String customerMethod,
      Instant customerConsentedAt,
      boolean outside,
      Long replacesItemId,
      String memo) {}

  @Transactional
  public PhoneConfirmationResponse confirm(
      StaffPrincipal principal, Long coordinationId, String idempotencyKey, JsonNode body) {
    policy.requireEnabled();
    if (principal.role() == StaffRole.DEPUTY) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    access.view(principal, coordinationId);
    return idempotentRequests.execute(
        principal,
        "visit-phone-confirmation:" + coordinationId,
        idempotencyKey,
        body,
        PhoneConfirmationResponse.class,
        () -> confirmOnce(principal, coordinationId, body));
  }

  private PhoneConfirmationResponse confirmOnce(
      StaffPrincipal principal, Long coordinationId, JsonNode body) {
    consentRestriction.requireWriteAllowed(principal.officeId(), CUSTOMER_DATA_SAVE);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    Input input = parse(body, now);
    VisitCoordination preview = access.view(principal, coordinationId);
    VisitCandidateProperty previewCandidate = candidate(input.candidateId(), coordinationId);
    if (previewCandidate.isCrossOffice()) {
      throw CustomerInput.invalid(
          "candidatePropertyId", FieldErrorCode.NOT_ALLOWED, "다른 사무소 매물은 승인자가 직접 선택해야 합니다.");
    }
    if (preview.getCustomerId() == null) {
      throw new BusinessException(ErrorCode.VISIT_REQUEST_INVALID_STATE);
    }
    PropertySummary property =
        propertyReferences
            .find(previewCandidate.getPropertyId())
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (property.archived()) {
      throw new BusinessException(ErrorCode.PROPERTY_ARCHIVED);
    }
    Long approvalId =
        approvalRepository.findUsablePrimaries(property.propertyId(), now).stream()
            .findFirst()
            .map(PropertyAccessApproval::getId)
            .orElseThrow(() -> new BusinessException(ErrorCode.ACCESS_APPROVAL_MISSING));
    Long managerId = preview.getManagerMembershipId();
    Set<String> customerKeys = contextFactory.customerLockKeys(preview);
    List<String> lockKeys = new ArrayList<>(customerKeys);
    lockKeys.add(ApprovalAccess.lockKey(approvalId));
    lockKeys.add(ScheduleLockKeys.manager(principal.officeId(), managerId));
    lockKeys.add(ScheduleLockKeys.property(property.officeId(), property.propertyId()));
    advisoryLock.lockAllForTransaction(lockKeys);
    entityManager.clear();

    PropertyAccessApproval approval =
        approvalRepository
            .findForUpdateById(approvalId)
            .filter(found -> found.isPrimary() && found.isUsableAt(now))
            .orElseThrow(() -> new BusinessException(ErrorCode.ACCESS_APPROVAL_MISSING));
    VisitCoordination coordination = access.lock(principal, coordinationId);
    if (coordination.getCustomerId() == null
        || !coordination.getManagerMembershipId().equals(managerId)
        || !contextFactory.customerLockKeys(coordination).equals(customerKeys)) {
      throw BusinessException.versionConflict(coordination.getVersion());
    }
    VisitCandidateProperty candidate = candidate(input.candidateId(), coordinationId);
    requireWithinPeriod(coordination, input);
    ItemHead replaced = requireOpenTarget(coordination, candidate, input);
    VisitApproverCondition condition =
        conditionRepository
            .findFirstByApprovalIdAndStatus(approvalId, ConditionStatus.ACTIVE)
            .orElseThrow(() -> new BusinessException(ErrorCode.APPROVER_CONDITION_MISSING));
    if (!now.isBefore(condition.getAppliesUntil())) {
      throw new BusinessException(ErrorCode.APPROVER_CONDITION_EXPIRED);
    }
    Set<String> overridden =
        requireFeasible(principal, coordination, candidate, approval, condition, replaced, input);

    if (replaced == null) {
      recorder.advanceToApplying(coordination, principal.membershipId(), REASON);
    }
    VisitRequest request =
        confirmedRequest(principal, coordination, candidate, property, condition, replaced, input);
    if (replaced != null) {
      outcomeService.cancelItem(
          replaced,
          ScheduleOutcomeService.CHANGE_REPLACED,
          principal.membershipId(),
          RequestStatusSource.SYSTEM,
          null,
          now,
          new Slot(input.start(), input.end()));
    }
    Long itemId = recorder.confirmVisit(request, coordination, candidate);
    staffRepository.insertConfirmation(
        new ConfirmationInsert(
            principal.officeId(),
            coordinationId,
            property.propertyId(),
            request.getId(),
            input.kind(),
            input.start(),
            input.approverMethod(),
            input.approverConsentedAt(),
            input.customerMethod(),
            input.customerConsentedAt(),
            overridden,
            input.memo(),
            principal.membershipId(),
            now));
    int closed =
        recorder
            .closeOverlapping(
                request, condition, RequestStatusSource.SYSTEM, "전화 합의 확정으로 시간 마감", now)
            .size();
    recorder.settle(
        coordination,
        replaced != null,
        StatusChangeSource.STAFF,
        RequestStatusSource.BROKER,
        principal.membershipId());
    coordination.touch(now);
    VisitCoordination saved = coordinationRepository.saveAndFlush(coordination);
    return new PhoneConfirmationResponse(
        saved.getId(),
        saved.getStatus().name(),
        saved.getVersion(),
        itemId,
        candidate.getId(),
        TimeRules.toDisplayOffset(input.start()),
        TimeRules.toDisplayOffset(input.end()),
        replaced == null ? null : replaced.id(),
        closed);
  }

  private VisitCandidateProperty candidate(Long candidateId, Long coordinationId) {
    return candidateRepository
        .findByIdAndCoordinationId(candidateId, coordinationId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private static void requireWithinPeriod(VisitCoordination coordination, Input input) {
    if (input.start().isBefore(TimeRules.startOfDisplayDay(coordination.getPeriodStartDate()))
        || input
            .end()
            .isAfter(TimeRules.endOfDisplayDayExclusive(coordination.getPeriodEndDate()))) {
      throw new BusinessException(ErrorCode.TIME_OUT_OF_RANGE);
    }
  }

  private ItemHead requireOpenTarget(
      VisitCoordination coordination, VisitCandidateProperty candidate, Input input) {
    if (requestRepository.existsByCandidatePropertyIdAndStatusIn(
        candidate.getId(), RequestStatus.ACTIVE)) {
      throw new BusinessException(ErrorCode.VISIT_REQUEST_DUPLICATE_ACTIVE);
    }
    List<ItemHead> scheduled = resultRepository.scheduledOf(coordination.getId());
    if (input.replacesItemId() != null) {
      if (coordination.getStatus().isFinished()) {
        throw new BusinessException(ErrorCode.VISIT_REQUEST_INVALID_STATE);
      }
      return scheduled.stream()
          .filter(item -> item.id().equals(input.replacesItemId()))
          .filter(item -> item.candidatePropertyId().equals(candidate.getId()))
          .findFirst()
          .orElseThrow(() -> new BusinessException(ErrorCode.VISIT_REQUEST_INVALID_STATE));
    }
    if (!OPEN.contains(coordination.getStatus())
        || candidate.isSkipped()
        || scheduled.stream()
            .anyMatch(item -> item.candidatePropertyId().equals(candidate.getId()))) {
      throw new BusinessException(ErrorCode.VISIT_REQUEST_INVALID_STATE);
    }
    return null;
  }

  private Set<String> requireFeasible(
      StaffPrincipal principal,
      VisitCoordination coordination,
      VisitCandidateProperty candidate,
      PropertyAccessApproval approval,
      VisitApproverCondition condition,
      ItemHead replaced,
      Input input) {
    List<String> violated =
        new ArrayList<>(
            VisitFeasibility.violated(
                contextFactory.build(
                    coordination,
                    candidate,
                    approval,
                    condition,
                    principal.membershipId(),
                    replaced == null ? null : replaced.id()),
                input.start(),
                input.end(),
                clock.instant(),
                true));
    if (recorder.deputyLocked(coordination)) {
      violated.add(0, VisitFeasibility.DEPUTY_VISIT_LOCKED);
    }
    Set<String> overridden = new LinkedHashSet<>();
    if (input.outside()
        && intentResolver.approverConsentStands(condition, input.approverConsentedAt())) {
      violated.stream().filter(APPROVER_EXCEPTIONS::contains).forEach(overridden::add);
      violated.removeAll(overridden);
    }
    if (input.customerMethod() != null
        && intentResolver.customerConsentStands(
            coordination.getId(), input.customerConsentedAt())) {
      violated.remove(VisitRequestChecker.CUSTOMER_TIME_MISMATCH);
    }
    if (!violated.isEmpty()) {
      throw BusinessException.withDetails(
          ErrorCode.APPROVER_CONDITION_VIOLATED, Map.of("violatedRules", violated));
    }
    return overridden;
  }

  private VisitRequest confirmedRequest(
      StaffPrincipal principal,
      VisitCoordination coordination,
      VisitCandidateProperty candidate,
      PropertySummary property,
      VisitApproverCondition condition,
      ItemHead replaced,
      Input input) {
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    VisitRequest draft =
        VisitRequest.submitNew(
            condition.getId(),
            condition.getApprovalId(),
            property.propertyId(),
            property.officeId(),
            null,
            principal.officeId(),
            principal.membershipId(),
            coordination.getId(),
            candidate.getId(),
            input.start(),
            input.end(),
            (int) Duration.between(input.start(), input.end()).toMinutes(),
            null,
            null,
            now);
    VisitRequest request =
        requestRepository.saveAndFlush(
            replaced == null ? draft : VisitRequest.submitChange(draft, replaced.id()));
    historyRepository.save(request.openingHistory(principal.membershipId()));
    for (RequestStatus next : List.of(RequestStatus.SELECTED, RequestStatus.CONFIRMED)) {
      historyRepository.save(
          request.moveTo(next, RequestStatusSource.BROKER, principal.membershipId(), REASON, now));
      request = requestRepository.saveAndFlush(request);
    }
    return request;
  }

  private static Input parse(JsonNode body, Instant now) {
    CustomerInput.requireObject(body, KEYS);
    Long candidateId = CustomerInput.requiredLong(body, "candidatePropertyId");
    Instant start = StaffCoordinationInput.gridInstant(body, "startAt", "startAt");
    Instant end = StaffCoordinationInput.gridInstant(body, "endAt", "endAt");
    if (!end.isAfter(start) || Duration.between(start, end).compareTo(LONGEST_VISIT) > 0) {
      throw CustomerInput.invalid("endAt", FieldErrorCode.OUT_OF_RANGE, "시작보다 늦고 4시간을 넘지 않아야 합니다.");
    }
    if (start.isBefore(now.minus(START_GRACE))) {
      throw CustomerInput.invalid("startAt", FieldErrorCode.OUT_OF_RANGE, "지난 시각으로 확정할 수 없습니다.");
    }
    String kind = StaffCoordinationInput.choice(body, "recordKind", KINDS);
    String approverMethod =
        StaffCoordinationInput.choice(
            body, "approverConsentMethod", StaffCoordinationInput.METHODS);
    Instant approverConsentedAt = consentedAt(body, "approverConsentedAt", now);
    boolean customerMethodGiven = !CustomerInput.isNull(body, "customerConsentMethod");
    boolean customerTimeGiven = !CustomerInput.isNull(body, "customerConsentedAt");
    String customerMethod = null;
    Instant customerConsentedAt = null;
    if (customerMethodGiven || customerTimeGiven) {
      customerMethod =
          StaffCoordinationInput.choice(
              body, "customerConsentMethod", StaffCoordinationInput.METHODS);
      customerConsentedAt = consentedAt(body, "customerConsentedAt", now);
    }
    boolean outside =
        !CustomerInput.isNull(body, "outsideApprovedTime")
            && CustomerInput.requiredBoolean(body, "outsideApprovedTime");
    return new Input(
        candidateId,
        start,
        end,
        kind,
        approverMethod,
        approverConsentedAt,
        customerMethod,
        customerConsentedAt,
        outside,
        CustomerInput.optionalLong(body, "replacesScheduleItemId"),
        StaffCoordinationInput.memo(body, "memo"));
  }

  private static Instant consentedAt(JsonNode body, String key, Instant now) {
    Instant value =
        CustomerInput.requiredDateTime(body, key).toInstant().truncatedTo(ChronoUnit.MICROS);
    if (value.isAfter(now) || value.isBefore(now.minus(CONSENT_PAST_LIMIT))) {
      throw CustomerInput.invalid(key, FieldErrorCode.OUT_OF_RANGE, "최근 7일 안의 지난 시각을 입력해야 합니다.");
    }
    return value;
  }
}
