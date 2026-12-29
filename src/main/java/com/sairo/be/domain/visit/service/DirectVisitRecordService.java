package com.sairo.be.domain.visit.service;

import static com.sairo.be.global.port.OfficeConsentRestriction.NEW_VISIT_LINK;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.customer.service.CustomerReferenceService;
import com.sairo.be.domain.property.service.PropertyReferenceService.PropertySummary;
import com.sairo.be.domain.visit.dto.response.DirectVisitRecordResponses.DirectVisitCustomersResponse;
import com.sairo.be.domain.visit.dto.response.DirectVisitRecordResponses.DirectVisitRecordResponse;
import com.sairo.be.domain.visit.dto.response.DirectVisitRecordResponses.RecordedVisit;
import com.sairo.be.domain.visit.dto.response.DirectVisitRecordResponses.VisitOverlap;
import com.sairo.be.domain.visit.entity.VisitCandidateProperty;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.repository.ScheduleBusyRepository;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository.ItemRow;
import com.sairo.be.domain.visit.repository.ScheduleResultRepository;
import com.sairo.be.domain.visit.repository.ScheduleResultRepository.HistoryInsert;
import com.sairo.be.domain.visit.repository.StaffCoordinationRepository;
import com.sairo.be.domain.visit.repository.VisitCandidatePropertyRepository;
import com.sairo.be.domain.visit.repository.VisitCoordinationRepository;
import com.sairo.be.domain.visit.service.DirectVisitOverlaps.Span;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.port.SettlementRecalculator;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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
public class DirectVisitRecordService {

  static final int MAX_CUSTOMERS = 1 + StaffCoordinationService.MAX_COMPANIONS;
  static final Duration RECORD_WINDOW = Duration.ofHours(24);
  static final Duration MAX_LENGTH = Duration.ofHours(4);

  private static final Duration DEFAULT_LENGTH =
      Duration.ofMinutes(VisitCandidateProperty.DEFAULT_VISIT_MINUTES);
  private static final Set<String> RECORD_KEYS =
      Set.of("visits", "customerIds", "managerMembershipId", "acknowledgeOverlaps");
  private static final Set<String> VISIT_KEYS = Set.of("propertyId", "visitedAt", "endedAt");

  private final DirectVisitRecordPolicy policy;
  private final OfficeConsentRestriction consentRestriction;
  private final IdempotentRequests idempotentRequests;
  private final CoordinationAccess access;
  private final VisitScheduleLocks locks;
  private final VisitManagerGate managerGate;
  private final DeputyAssignmentGate assignmentGate;
  private final CandidateAdmission candidateAdmission;
  private final CustomerReferenceService customerReferences;
  private final ScheduleBusyRepository busyRepository;
  private final DirectVisitOverlaps overlaps;
  private final VisitCoordinationRepository coordinationRepository;
  private final VisitCandidatePropertyRepository candidateRepository;
  private final ScheduleItemRepository itemRepository;
  private final ScheduleResultRepository resultRepository;
  private final StaffCoordinationRepository staffRepository;
  private final CoordinationStatusService statusService;
  private final SettlementRecalculator settlementRecalculator;
  private final DirectVisitRecordView view;
  private final Clock clock;

  public DirectVisitRecordService(
      DirectVisitRecordPolicy policy,
      OfficeConsentRestriction consentRestriction,
      IdempotentRequests idempotentRequests,
      CoordinationAccess access,
      VisitScheduleLocks locks,
      VisitManagerGate managerGate,
      DeputyAssignmentGate assignmentGate,
      CandidateAdmission candidateAdmission,
      CustomerReferenceService customerReferences,
      ScheduleBusyRepository busyRepository,
      DirectVisitOverlaps overlaps,
      VisitCoordinationRepository coordinationRepository,
      VisitCandidatePropertyRepository candidateRepository,
      ScheduleItemRepository itemRepository,
      ScheduleResultRepository resultRepository,
      StaffCoordinationRepository staffRepository,
      CoordinationStatusService statusService,
      SettlementRecalculator settlementRecalculator,
      DirectVisitRecordView view,
      Clock clock) {
    this.policy = policy;
    this.consentRestriction = consentRestriction;
    this.idempotentRequests = idempotentRequests;
    this.access = access;
    this.locks = locks;
    this.managerGate = managerGate;
    this.assignmentGate = assignmentGate;
    this.candidateAdmission = candidateAdmission;
    this.customerReferences = customerReferences;
    this.busyRepository = busyRepository;
    this.overlaps = overlaps;
    this.coordinationRepository = coordinationRepository;
    this.candidateRepository = candidateRepository;
    this.itemRepository = itemRepository;
    this.resultRepository = resultRepository;
    this.staffRepository = staffRepository;
    this.statusService = statusService;
    this.settlementRecalculator = settlementRecalculator;
    this.view = view;
    this.clock = clock;
  }

  @Transactional
  public DirectVisitRecordResponse record(
      StaffPrincipal principal, String idempotencyKey, JsonNode body) {
    policy.requireEnabled();
    consentRestriction.requireWriteAllowed(principal.officeId(), NEW_VISIT_LINK);
    if (idempotencyKey == null || idempotencyKey.isBlank()) {
      throw CustomerInput.invalid(
          IdempotentRequests.HEADER, FieldErrorCode.REQUIRED, "멱등 키가 필요합니다.");
    }
    return idempotentRequests.execute(
        principal,
        "VISIT_DIRECT_RECORD",
        idempotencyKey,
        body,
        DirectVisitRecordResponse.class,
        () -> save(principal, body));
  }

  private DirectVisitRecordResponse save(StaffPrincipal principal, JsonNode body) {
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    CustomerInput.requireObject(body, RECORD_KEYS);
    List<Span> spans = visits(body, now);
    List<Long> requestedCustomers = customerIds(body, false);
    Long requestedManager = CustomerInput.optionalLong(body, "managerMembershipId");
    boolean acknowledged =
        !CustomerInput.isNull(body, "acknowledgeOverlaps")
            && CustomerInput.requiredBoolean(body, "acknowledgeOverlaps");
    Long managerId = requestedManager == null ? principal.membershipId() : requestedManager;
    managerGate.requireDeputyAllowed(principal, managerId);
    managerGate.requireAssignable(principal.officeId(), managerId);
    List<Long> propertyIds = spans.stream().map(Span::propertyId).toList();
    for (Long propertyId : propertyIds) {
      PropertySummary property = candidateAdmission.admit(principal, propertyId);
      if (!property.officeId().equals(principal.officeId())) {
        throw new BusinessException(ErrorCode.CANDIDATE_NOT_ALLOWED);
      }
    }
    assignmentGate.requireAssignedProperties(principal, propertyIds);
    locks.offices(List.of(), principal.officeId());
    List<Long> customers = List.copyOf(lockCustomers(principal, requestedCustomers));
    List<VisitOverlap> found = overlaps.ofRecord(principal, managerId, customers, spans);
    if (!found.isEmpty() && !acknowledged) {
      throw BusinessException.withDetails(ErrorCode.SCHEDULE_CONFLICT, Map.of("overlaps", found));
    }

    List<Instant> times = spans.stream().map(Span::from).sorted().toList();
    VisitCoordination coordination =
        coordinationRepository.saveAndFlush(
            VisitCoordination.recordedByStaff(
                principal.officeId(),
                customers.isEmpty() ? null : customers.getFirst(),
                managerId,
                TimeRules.displayDate(times.getFirst()),
                TimeRules.displayDate(times.getLast())));
    statusService.recordDirectVisit(coordination, principal.membershipId(), now);
    List<RecordedVisit> saved = new ArrayList<>();
    int order = 1;
    for (Span span : spans) {
      saved.add(saveVisit(principal, coordination, span, order++, now));
    }
    for (Long companion : customers.stream().skip(1).toList()) {
      staffRepository.addCompanion(
          principal.officeId(), coordination.getId(), companion, principal.membershipId(), now);
    }
    settlementRecalculator.recalculateForCoordination(
        principal.officeId(), coordination.getId(), times);
    return new DirectVisitRecordResponse(
        coordination.getId(),
        coordination.getStatus().name(),
        coordination.getCustomerId(),
        managerId,
        saved,
        view.of(coordination),
        found,
        coordination.getVersion());
  }

  private RecordedVisit saveVisit(
      StaffPrincipal principal, VisitCoordination coordination, Span span, int order, Instant now) {
    VisitCandidateProperty candidate =
        candidateRepository.saveAndFlush(
            VisitCandidateProperty.of(
                coordination.getId(),
                principal.officeId(),
                span.propertyId(),
                principal.officeId(),
                order));
    Long itemId =
        itemRepository.insertCompleted(
            coordination.getId(),
            principal.officeId(),
            candidate.getId(),
            span.from(),
            span.to(),
            order,
            principal.membershipId(),
            now);
    resultRepository.insertHistory(
        new HistoryInsert(
            itemId,
            null,
            "COMPLETED",
            null,
            span.from(),
            span.from(),
            now,
            principal.membershipId(),
            null,
            null,
            null));
    return new RecordedVisit(
        itemId,
        candidate.getId(),
        span.propertyId(),
        TimeRules.toDisplayOffset(span.from()),
        TimeRules.toDisplayOffset(span.to()));
  }

  @Transactional
  public DirectVisitCustomersResponse attachCustomers(
      StaffPrincipal principal, Long coordinationId, long expectedVersion, JsonNode body) {
    policy.requireEnabled();
    consentRestriction.requireWriteAllowed(principal.officeId(), NEW_VISIT_LINK);
    CustomerInput.requireObject(body, Set.of("customerIds"));
    List<Long> requested = customerIds(body, true);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    VisitCoordination coordination = access.lock(principal, coordinationId);
    if (coordination.getVersion() != expectedVersion) {
      throw BusinessException.versionConflict(coordination.getVersion());
    }
    if (!coordination.isDirectlyRecorded()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    managerGate.requireDeputyAllowed(principal, coordination.getManagerMembershipId());
    Set<Long> added = lockCustomers(principal, requested);
    Set<Long> linked = new HashSet<>();
    if (coordination.getCustomerId() != null) {
      linked.add(busyRepository.rootCustomer(coordination.getCustomerId()));
    }
    staffRepository.companionsOf(coordinationId).stream()
        .map(busyRepository::rootCustomer)
        .forEach(linked::add);
    added.removeAll(linked);
    if (linked.size() + added.size() > MAX_CUSTOMERS) {
      throw tooManyCustomers();
    }
    if (added.isEmpty()) {
      return new DirectVisitCustomersResponse(
          coordinationId, coordination.getVersion(), view.of(coordination), List.of());
    }
    List<VisitOverlap> found =
        overlaps.ofCustomers(
            principal, coordination.getManagerMembershipId(), added, spansOf(coordinationId));
    List<Long> companions = new ArrayList<>(added);
    if (coordination.getCustomerId() == null) {
      coordination.attachCustomer(companions.removeFirst(), now);
    }
    for (Long companion : companions) {
      staffRepository.addCompanion(
          principal.officeId(), coordinationId, companion, principal.membershipId(), now);
    }
    coordination.touch(now);
    VisitCoordination saved = coordinationRepository.saveAndFlush(coordination);
    return new DirectVisitCustomersResponse(
        coordinationId, saved.getVersion(), view.of(saved), found);
  }

  private List<Span> spansOf(Long coordinationId) {
    return itemRepository.listByCoordination(coordinationId).stream()
        .filter(item -> item.startAt() != null && item.endAt() != null)
        .map((ItemRow item) -> new Span(null, item.startAt(), item.endAt()))
        .toList();
  }

  private Set<Long> lockCustomers(StaffPrincipal principal, Collection<Long> requested) {
    Map<Long, Long> finals = new HashMap<>();
    for (Long customerId : requested.stream().sorted(Comparator.naturalOrder()).toList()) {
      Long finalId = customerReferences.lockActiveFinalId(principal.officeId(), customerId);
      assignmentGate.requireAssignedCustomer(principal, customerId, finalId);
      finals.put(customerId, finalId);
    }
    Set<Long> ordered = new LinkedHashSet<>();
    requested.forEach(customerId -> ordered.add(finals.get(customerId)));
    return ordered;
  }

  private static List<Span> visits(JsonNode body, Instant now) {
    JsonNode node = body.get("visits");
    if (node == null || !node.isArray() || node.isEmpty()) {
      throw CustomerInput.invalid("visits", FieldErrorCode.REQUIRED, "방문한 매물을 1개 이상 입력해 주세요.");
    }
    if (node.size() > VisitCandidateProperty.MAX_PER_COORDINATION) {
      throw CustomerInput.invalid(
          "visits",
          FieldErrorCode.OUT_OF_RANGE,
          "방문한 매물은 " + VisitCandidateProperty.MAX_PER_COORDINATION + "개까지입니다.");
    }
    List<Span> spans = new ArrayList<>();
    Set<Long> properties = new HashSet<>();
    for (int index = 0; index < node.size(); index++) {
      Span span = visit(node.get(index), "visits[" + index + "].", now);
      if (!properties.add(span.propertyId())) {
        throw CustomerInput.invalid(
            "visits[" + index + "].propertyId", FieldErrorCode.INVALID_VALUE, "중복된 매물이 있습니다.");
      }
      spans.add(span);
    }
    return spans;
  }

  private static Span visit(JsonNode node, String prefix, Instant now) {
    CustomerInput.requireObject(node, VISIT_KEYS);
    Long propertyId = CustomerInput.requiredLong(node, "propertyId");
    Instant from = instant(CustomerInput.requiredDateTime(node, "visitedAt"));
    if (from.isAfter(now)) {
      throw CustomerInput.invalid(
          prefix + "visitedAt",
          FieldErrorCode.OUT_OF_RANGE,
          "아직 시작하지 않은 방문은 기록할 수 없습니다. 방문 조율로 약속을 잡아 주세요.");
    }
    if (from.isBefore(now.minus(RECORD_WINDOW))) {
      throw CustomerInput.invalid(
          prefix + "visitedAt", FieldErrorCode.OUT_OF_RANGE, "24시간 안에 한 방문만 기록할 수 있습니다.");
    }
    OffsetDateTime ended = CustomerInput.optionalDateTime(node, "endedAt");
    Instant to = ended == null ? from.plus(DEFAULT_LENGTH) : instant(ended);
    if (!to.isAfter(from) || to.isAfter(from.plus(MAX_LENGTH))) {
      throw CustomerInput.invalid(
          prefix + "endedAt", FieldErrorCode.OUT_OF_RANGE, "끝난 시각은 시작 뒤 4시간 안이어야 합니다.");
    }
    return new Span(propertyId, from, to);
  }

  private static Instant instant(OffsetDateTime value) {
    return value.toInstant().truncatedTo(ChronoUnit.MICROS);
  }

  private static List<Long> customerIds(JsonNode body, boolean required) {
    JsonNode node = body.get("customerIds");
    if (node == null || node.isNull() || (node.isArray() && node.isEmpty())) {
      if (required) {
        throw CustomerInput.invalid("customerIds", FieldErrorCode.REQUIRED, "고객을 1명 이상 골라 주세요.");
      }
      return List.of();
    }
    if (!node.isArray()) {
      throw CustomerInput.invalid("customerIds", FieldErrorCode.TYPE_MISMATCH, "배열이어야 합니다.");
    }
    if (node.size() > MAX_CUSTOMERS) {
      throw tooManyCustomers();
    }
    Set<Long> ids = new LinkedHashSet<>();
    for (JsonNode element : node) {
      if (!element.isIntegralNumber() || !element.canConvertToLong()) {
        throw CustomerInput.invalid("customerIds", FieldErrorCode.TYPE_MISMATCH, "정수 배열이어야 합니다.");
      }
      if (!ids.add(element.longValue())) {
        throw CustomerInput.invalid("customerIds", FieldErrorCode.INVALID_VALUE, "중복된 고객이 있습니다.");
      }
    }
    return List.copyOf(ids);
  }

  private static BusinessException tooManyCustomers() {
    return CustomerInput.invalid(
        "customerIds", FieldErrorCode.OUT_OF_RANGE, "고객은 " + MAX_CUSTOMERS + "명까지입니다.");
  }
}
