package com.sairo.be.domain.visit.service;

import static com.sairo.be.global.port.OfficeConsentRestriction.CUSTOMER_DATA_SAVE;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.customer.service.CustomerReferenceService;
import com.sairo.be.domain.property.service.ManagingMemberDirectory;
import com.sairo.be.domain.visit.dto.response.StaffCoordinationResponses.Companion;
import com.sairo.be.domain.visit.dto.response.StaffCoordinationResponses.PhoneConfirmation;
import com.sairo.be.domain.visit.dto.response.StaffCoordinationResponses.SkippedCandidate;
import com.sairo.be.domain.visit.dto.response.StaffCoordinationResponses.StaffAvailability;
import com.sairo.be.domain.visit.dto.response.StaffCoordinationResponses.StaffAvailabilitySlot;
import com.sairo.be.domain.visit.dto.response.StaffCoordinationResponses.StaffCoordinationChangeResponse;
import com.sairo.be.domain.visit.dto.response.StaffCoordinationResponses.StaffCoordinationResponse;
import com.sairo.be.domain.visit.entity.CoordinationStatus;
import com.sairo.be.domain.visit.entity.RequestStatus;
import com.sairo.be.domain.visit.entity.StatusChangeSource;
import com.sairo.be.domain.visit.entity.VisitCandidateProperty;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.repository.ScheduleBusyRepository;
import com.sairo.be.domain.visit.repository.ScheduleBusyRepository.BusyVisit;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository.ItemRow;
import com.sairo.be.domain.visit.repository.StaffCoordinationRepository;
import com.sairo.be.domain.visit.repository.StaffCoordinationRepository.SlotRow;
import com.sairo.be.domain.visit.repository.VisitCandidatePropertyRepository;
import com.sairo.be.domain.visit.repository.VisitCoordinationRepository;
import com.sairo.be.domain.visit.repository.VisitCustomerLinkRepository;
import com.sairo.be.domain.visit.repository.VisitRequestRepository;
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
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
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
public class StaffCoordinationService {

  static final int MAX_SLOTS = 50;
  static final int MAX_COMPANIONS = 5;
  private static final Set<String> AVAILABILITY_KEYS =
      Set.of("contactMethod", "heardAt", "timeSlots");
  private static final Set<String> SLOT_KEYS = Set.of("startsAt", "endsAt");
  private static final Set<String> SKIP_REASONS =
      Set.of("CUSTOMER_DECLINED", "APPROVER_UNAVAILABLE", "PROPERTY_UNAVAILABLE", "OTHER");
  private static final Set<CoordinationStatus> OPEN =
      Set.of(
          CoordinationStatus.TIME_COLLECTING,
          CoordinationStatus.COORDINATABLE,
          CoordinationStatus.FINAL_CONFIRMATION_REQUIRED,
          CoordinationStatus.APPLYING);
  private static final Set<CoordinationStatus> RESTORABLE =
      Set.of(
          CoordinationStatus.TIME_COLLECTING,
          CoordinationStatus.COORDINATABLE,
          CoordinationStatus.FINAL_CONFIRMATION_REQUIRED,
          CoordinationStatus.APPLYING,
          CoordinationStatus.CONFIRMED);

  private final StaffCoordinationPolicy policy;
  private final CoordinationAccess access;
  private final IdempotentRequests idempotentRequests;
  private final StaffCoordinationRepository staffRepository;
  private final VisitCoordinationRepository coordinationRepository;
  private final VisitCandidatePropertyRepository candidateRepository;
  private final VisitCustomerLinkRepository linkRepository;
  private final VisitRequestRepository requestRepository;
  private final ScheduleItemRepository itemRepository;
  private final ScheduleBusyRepository busyRepository;
  private final FeasibilityContextFactory contextFactory;
  private final CoordinationStatusService statusService;
  private final VisitConfirmationRecorder recorder;
  private final CustomerReferenceService customerReferences;
  private final DeputyAssignmentGate assignmentGate;
  private final ManagingMemberDirectory memberDirectory;
  private final AdvisoryLock advisoryLock;
  private final OfficeConsentRestriction consentRestriction;
  private final EntityManager entityManager;
  private final Clock clock;

  public StaffCoordinationService(
      StaffCoordinationPolicy policy,
      CoordinationAccess access,
      IdempotentRequests idempotentRequests,
      StaffCoordinationRepository staffRepository,
      VisitCoordinationRepository coordinationRepository,
      VisitCandidatePropertyRepository candidateRepository,
      VisitCustomerLinkRepository linkRepository,
      VisitRequestRepository requestRepository,
      ScheduleItemRepository itemRepository,
      ScheduleBusyRepository busyRepository,
      FeasibilityContextFactory contextFactory,
      CoordinationStatusService statusService,
      VisitConfirmationRecorder recorder,
      CustomerReferenceService customerReferences,
      DeputyAssignmentGate assignmentGate,
      ManagingMemberDirectory memberDirectory,
      AdvisoryLock advisoryLock,
      OfficeConsentRestriction consentRestriction,
      EntityManager entityManager,
      Clock clock) {
    this.policy = policy;
    this.access = access;
    this.idempotentRequests = idempotentRequests;
    this.staffRepository = staffRepository;
    this.coordinationRepository = coordinationRepository;
    this.candidateRepository = candidateRepository;
    this.linkRepository = linkRepository;
    this.requestRepository = requestRepository;
    this.itemRepository = itemRepository;
    this.busyRepository = busyRepository;
    this.contextFactory = contextFactory;
    this.statusService = statusService;
    this.recorder = recorder;
    this.customerReferences = customerReferences;
    this.assignmentGate = assignmentGate;
    this.memberDirectory = memberDirectory;
    this.advisoryLock = advisoryLock;
    this.consentRestriction = consentRestriction;
    this.entityManager = entityManager;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public StaffCoordinationResponse view(StaffPrincipal principal, Long coordinationId) {
    access.view(principal, coordinationId);
    if (!policy.enabled()) {
      return new StaffCoordinationResponse(false, null, List.of(), List.of(), List.of());
    }
    Map<Long, String> memberNames = new HashMap<>();
    boolean inUse = staffTimesInUse(coordinationId);
    StaffAvailability availability =
        staffRepository
            .latestAvailability(coordinationId)
            .map(
                row ->
                    new StaffAvailability(
                        row.contactMethod(),
                        TimeRules.toDisplayOffset(row.heardAt()),
                        TimeRules.toDisplayOffset(row.recordedAt()),
                        memberNames.computeIfAbsent(row.recordedByMembershipId(), this::nameOf),
                        inUse,
                        staffRepository.slotsOf(row.id()).stream()
                            .map(
                                slot ->
                                    new StaffAvailabilitySlot(
                                        TimeRules.toDisplayOffset(slot.startsAt()),
                                        TimeRules.toDisplayOffset(slot.endsAt())))
                            .toList()))
            .orElse(null);
    List<Long> companionIds = staffRepository.companionsOf(coordinationId);
    Map<Long, String> customerNames = customerReferences.names(companionIds);
    return new StaffCoordinationResponse(
        true,
        availability,
        companionIds.stream()
            .map(id -> new Companion(id, customerNames.getOrDefault(id, "")))
            .toList(),
        candidateRepository.findByCoordinationIdOrderBySortOrderAscIdAsc(coordinationId).stream()
            .filter(VisitCandidateProperty::isSkipped)
            .map(
                candidate ->
                    new SkippedCandidate(
                        candidate.getId(),
                        candidate.getSkipReasonCode(),
                        TimeRules.toDisplayOffset(candidate.getSkippedAt())))
            .toList(),
        staffRepository.confirmationsOf(principal.officeId(), coordinationId).stream()
            .map(
                row ->
                    new PhoneConfirmation(
                        row.scheduleItemId(),
                        row.candidatePropertyId(),
                        row.recordKind(),
                        row.approverConsentMethod(),
                        TimeRules.toDisplayOffset(row.approverConsentedAt()),
                        row.customerConsentMethod(),
                        TimeRules.toDisplayOffset(row.customerConsentedAt()),
                        row.outsideApprovedTime(),
                        memberNames.computeIfAbsent(row.recordedByMembershipId(), this::nameOf)))
            .toList());
  }

  @Transactional
  public StaffCoordinationChangeResponse recordAvailability(
      StaffPrincipal principal, Long coordinationId, String idempotencyKey, JsonNode body) {
    policy.requireEnabled();
    access.view(principal, coordinationId);
    return idempotentRequests.execute(
        principal,
        "visit-staff-availability:" + coordinationId,
        idempotencyKey,
        body,
        StaffCoordinationChangeResponse.class,
        () -> recordAvailabilityOnce(principal, coordinationId, body));
  }

  private StaffCoordinationChangeResponse recordAvailabilityOnce(
      StaffPrincipal principal, Long coordinationId, JsonNode body) {
    consentRestriction.requireWriteAllowed(principal.officeId(), CUSTOMER_DATA_SAVE);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    CustomerInput.requireObject(body, AVAILABILITY_KEYS);
    String method =
        StaffCoordinationInput.choice(body, "contactMethod", StaffCoordinationInput.METHODS);
    Instant heardAt =
        CustomerInput.requiredDateTime(body, "heardAt").toInstant().truncatedTo(ChronoUnit.MICROS);
    if (heardAt.isAfter(now)
        || heardAt.isBefore(now.minus(PhoneConfirmationService.CONSENT_PAST_LIMIT))) {
      throw CustomerInput.invalid(
          "heardAt", FieldErrorCode.OUT_OF_RANGE, "최근 7일 안의 지난 시각을 입력해야 합니다.");
    }
    List<SlotRow> slots = slots(body);
    VisitCoordination coordination = access.lock(principal, coordinationId);
    if (coordination.getCustomerId() == null) {
      throw new BusinessException(ErrorCode.VISIT_REQUEST_INVALID_STATE);
    }
    if (!coordination.getStatus().acceptsCustomerResponse()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant from = TimeRules.startOfDisplayDay(coordination.getPeriodStartDate());
    Instant until = TimeRules.endOfDisplayDayExclusive(coordination.getPeriodEndDate());
    if (slots.stream()
        .anyMatch(slot -> slot.startsAt().isBefore(from) || slot.endsAt().isAfter(until))) {
      throw new BusinessException(ErrorCode.TIME_OUT_OF_RANGE);
    }
    staffRepository.insertAvailability(
        principal.officeId(),
        coordinationId,
        method,
        heardAt,
        principal.membershipId(),
        now,
        slots);
    boolean inUse =
        staffRepository
            .latestAvailability(coordinationId)
            .filter(row -> row.recordedAt().equals(now) && row.heardAt().equals(heardAt))
            .filter(row -> staffTimesInUse(coordinationId))
            .isPresent();
    if (inUse
        && (coordination.getStatus() == CoordinationStatus.TIME_COLLECTING
            || coordination.getStatus() == CoordinationStatus.FINAL_CONFIRMATION_REQUIRED)) {
      statusService.move(
          coordination,
          CoordinationStatus.COORDINATABLE,
          StatusChangeSource.STAFF,
          principal.membershipId(),
          "고객 가능 시간 대리 기록");
    }
    return save(coordination, now);
  }

  @Transactional
  public StaffCoordinationChangeResponse skip(
      StaffPrincipal principal,
      Long coordinationId,
      Long candidateId,
      long expectedVersion,
      JsonNode body) {
    requireAgent(principal);
    CustomerInput.requireObject(body, Set.of("reasonCode"));
    String reasonCode = StaffCoordinationInput.choice(body, "reasonCode", SKIP_REASONS);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    VisitCoordination coordination = access.lock(principal, coordinationId);
    VisitCandidateProperty candidate = candidate(coordinationId, candidateId);
    if (candidate.isSkipped()) {
      return response(coordination);
    }
    requireOpen(coordination, expectedVersion);
    boolean visited =
        itemRepository.listByCoordination(coordinationId).stream()
            .anyMatch(item -> item.kept() && item.candidatePropertyId().equals(candidateId));
    if (visited
        || requestRepository.existsByCandidatePropertyIdAndStatusIn(
            candidateId, RequestStatus.ACTIVE)
        || candidateRepository.countByCoordinationIdAndSkippedAtIsNull(coordinationId) <= 1) {
      throw new BusinessException(ErrorCode.VISIT_REQUEST_INVALID_STATE);
    }
    candidate.skip(reasonCode, now);
    candidateRepository.saveAndFlush(candidate);
    staffRepository.recordEvent(
        principal.officeId(),
        coordinationId,
        "CANDIDATE_SKIPPED",
        candidateId,
        reasonCode,
        principal.membershipId(),
        now);
    if (recorder.allConfirmed(coordination)) {
      recorder.advanceToApplying(coordination, principal.membershipId(), "남은 후보 매물 건너뛰기");
      recorder.conclude(
          coordination,
          StatusChangeSource.STAFF,
          principal.membershipId(),
          "건너뛴 매물을 빼고 모든 후보 매물이 확정되었다.");
    }
    return save(coordination, now);
  }

  @Transactional
  public StaffCoordinationChangeResponse restore(
      StaffPrincipal principal, Long coordinationId, Long candidateId, long expectedVersion) {
    requireAgent(principal);
    Set<String> lockKeys = scheduleLockKeys(access.view(principal, coordinationId));
    advisoryLock.lockAllForTransaction(lockKeys);
    entityManager.clear();
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    VisitCoordination coordination = access.lock(principal, coordinationId);
    VisitCandidateProperty candidate = candidate(coordinationId, candidateId);
    if (!candidate.isSkipped()) {
      return response(coordination);
    }
    requireStatus(coordination, expectedVersion, RESTORABLE);
    if (!scheduleLockKeys(coordination).equals(lockKeys)) {
      throw BusinessException.versionConflict(coordination.getVersion());
    }
    candidate.restore();
    candidateRepository.saveAndFlush(candidate);
    recorder.reserveTravel(coordination, now);
    staffRepository.recordEvent(
        principal.officeId(),
        coordinationId,
        "CANDIDATE_RESTORED",
        candidateId,
        null,
        principal.membershipId(),
        now);
    if (coordination.getStatus() == CoordinationStatus.CONFIRMED) {
      statusService.move(
          coordination,
          CoordinationStatus.FINAL_CONFIRMATION_REQUIRED,
          StatusChangeSource.STAFF,
          principal.membershipId(),
          "건너뛴 매물을 되돌려 남은 매물을 다시 조율한다.");
    }
    return save(coordination, now);
  }

  @Transactional
  public StaffCoordinationChangeResponse addCompanion(
      StaffPrincipal principal, Long coordinationId, long expectedVersion, JsonNode body) {
    policy.requireEnabled();
    consentRestriction.requireWriteAllowed(principal.officeId(), CUSTOMER_DATA_SAVE);
    CustomerInput.requireObject(body, Set.of("customerId"));
    Long requestedId = CustomerInput.requiredLong(body, "customerId");
    access.view(principal, coordinationId);
    Long root = busyRepository.rootCustomer(requestedId);
    advisoryLock.lockForTransaction(ScheduleLockKeys.customer(principal.officeId(), root));
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    VisitCoordination coordination = access.lock(principal, coordinationId);
    if (coordination.getCustomerId() == null) {
      throw new BusinessException(ErrorCode.VISIT_REQUEST_INVALID_STATE);
    }
    Long finalId = customerReferences.lockActiveFinalId(principal.officeId(), requestedId);
    assignmentGate.requireAssignedCustomer(principal, requestedId, finalId);
    if (!finalId.equals(root)) {
      throw BusinessException.versionConflict(coordination.getVersion());
    }
    List<Long> companions = staffRepository.companionsOf(coordinationId);
    if (companions.stream().map(busyRepository::rootCustomer).anyMatch(finalId::equals)) {
      return response(coordination);
    }
    if (busyRepository.rootCustomer(coordination.getCustomerId()).equals(finalId)) {
      throw CustomerInput.invalid("customerId", FieldErrorCode.INVALID_VALUE, "이미 이 조율의 대표 고객입니다.");
    }
    requireUnfinished(coordination, expectedVersion);
    if (companions.size() >= MAX_COMPANIONS) {
      throw CustomerInput.invalid(
          "customerId", FieldErrorCode.OUT_OF_RANGE, "함께 볼 고객은 " + MAX_COMPANIONS + "명까지입니다.");
    }
    requireNoConflict(coordinationId, finalId);
    staffRepository.addCompanion(
        principal.officeId(), coordinationId, finalId, principal.membershipId(), now);
    staffRepository.recordEvent(
        principal.officeId(),
        coordinationId,
        "COMPANION_ADDED",
        null,
        null,
        principal.membershipId(),
        now);
    return save(coordination, now);
  }

  @Transactional
  public StaffCoordinationChangeResponse removeCompanion(
      StaffPrincipal principal, Long coordinationId, Long customerId, long expectedVersion) {
    policy.requireEnabled();
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    VisitCoordination coordination = access.lock(principal, coordinationId);
    if (!staffRepository.companionsOf(coordinationId).contains(customerId)) {
      return response(coordination);
    }
    requireUnfinished(coordination, expectedVersion);
    staffRepository.removeCompanion(principal.officeId(), coordinationId, customerId);
    staffRepository.recordEvent(
        principal.officeId(),
        coordinationId,
        "COMPANION_REMOVED",
        null,
        null,
        principal.membershipId(),
        now);
    return save(coordination, now);
  }

  private void requireNoConflict(Long coordinationId, Long companionId) {
    List<BusyVisit> busy =
        busyRepository.forCustomersAndCompanions(busyRepository.customerGroup(companionId)).stream()
            .filter(visit -> !visit.coordinationId().equals(coordinationId))
            .toList();
    for (ItemRow item : itemRepository.listByCoordination(coordinationId)) {
      if ("SCHEDULED".equals(item.result())
          && item.startAt() != null
          && item.endAt() != null
          && !VisitFeasibility.busyHits(
                  item.startAt(), item.endAt(), travelMinutes(item), List.of(), busy, List.of())
              .isEmpty()) {
        throw BusinessException.withDetails(
            ErrorCode.APPROVER_CONDITION_VIOLATED,
            Map.of("violatedRules", List.of(VisitRequestChecker.CUSTOMER_CONFLICT)));
      }
    }
  }

  private static int travelMinutes(ItemRow item) {
    return item.travelEndsAt() == null
        ? 0
        : Math.toIntExact(ChronoUnit.MINUTES.between(item.endAt(), item.travelEndsAt()));
  }

  private boolean staffTimesInUse(Long coordinationId) {
    return contextFactory
        .customerTimes(
            coordinationId,
            linkRepository.findFirstByCoordinationIdOrderByIdDesc(coordinationId).orElse(null))
        .fromStaff();
  }

  private Set<String> scheduleLockKeys(VisitCoordination coordination) {
    Set<String> keys =
        coordination.getCustomerId() == null
            ? new LinkedHashSet<>()
            : contextFactory.customerLockKeys(coordination);
    keys.add(
        ScheduleLockKeys.manager(
            coordination.getOfficeId(), coordination.getManagerMembershipId()));
    return keys;
  }

  private void requireAgent(StaffPrincipal principal) {
    policy.requireEnabled();
    if (principal.role() == StaffRole.DEPUTY) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private VisitCandidateProperty candidate(Long coordinationId, Long candidateId) {
    return candidateRepository
        .findByIdAndCoordinationId(candidateId, coordinationId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private static void requireOpen(VisitCoordination coordination, long expectedVersion) {
    requireStatus(coordination, expectedVersion, OPEN);
  }

  private static void requireStatus(
      VisitCoordination coordination, long expectedVersion, Set<CoordinationStatus> allowed) {
    requireVersion(coordination, expectedVersion);
    if (!allowed.contains(coordination.getStatus())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  private static void requireUnfinished(VisitCoordination coordination, long expectedVersion) {
    requireVersion(coordination, expectedVersion);
    if (coordination.getStatus().isFinished()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  private static void requireVersion(VisitCoordination coordination, long expectedVersion) {
    if (coordination.getVersion() != expectedVersion) {
      throw BusinessException.versionConflict(coordination.getVersion());
    }
  }

  private StaffCoordinationChangeResponse save(VisitCoordination coordination, Instant now) {
    coordination.touch(now);
    return response(coordinationRepository.saveAndFlush(coordination));
  }

  private static StaffCoordinationChangeResponse response(VisitCoordination coordination) {
    return new StaffCoordinationChangeResponse(
        coordination.getId(), coordination.getStatus().name(), coordination.getVersion());
  }

  private String nameOf(Long membershipId) {
    return memberDirectory
        .find(membershipId)
        .map(ManagingMemberDirectory.ManagingMember::displayName)
        .orElse(null);
  }

  private static List<SlotRow> slots(JsonNode body) {
    JsonNode node = body.get("timeSlots");
    if (node == null || !node.isArray() || node.isEmpty()) {
      throw CustomerInput.invalid("timeSlots", FieldErrorCode.REQUIRED, "가능한 시간을 한 개 이상 입력합니다.");
    }
    if (node.size() > MAX_SLOTS) {
      throw CustomerInput.invalid(
          "timeSlots", FieldErrorCode.OUT_OF_RANGE, "한 번에 " + MAX_SLOTS + "개까지 입력할 수 있습니다.");
    }
    Set<SlotRow> slots = new LinkedHashSet<>();
    for (JsonNode element : node) {
      CustomerInput.requireObject(element, SLOT_KEYS);
      Instant startsAt = StaffCoordinationInput.gridInstant(element, "startsAt", "timeSlots");
      Instant endsAt = StaffCoordinationInput.gridInstant(element, "endsAt", "timeSlots");
      if (!endsAt.isAfter(startsAt)) {
        throw CustomerInput.invalid(
            "timeSlots", FieldErrorCode.INVALID_VALUE, "종료 시각은 시작 시각보다 늦어야 합니다.");
      }
      slots.add(new SlotRow(startsAt, endsAt));
    }
    return List.copyOf(slots);
  }
}
