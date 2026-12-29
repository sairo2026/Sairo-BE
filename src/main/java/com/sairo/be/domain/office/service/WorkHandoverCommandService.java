package com.sairo.be.domain.office.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.repository.MembershipRecordRepository;
import com.sairo.be.domain.office.repository.MembershipRecordRepository.Row;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.MemberWorkHandover.WorkKind;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.OfficeMembershipLock;
import java.time.Clock;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class WorkHandoverCommandService {

  public record WorkHandoverResult(
      Long fromMembershipId,
      Long toMembershipId,
      Map<String, Integer> handedOver,
      long contractsNotHandedOver,
      long visitsNotHandedOver) {}

  private static final Set<String> KEYS = Set.of("toMembershipId", "kinds");
  private static final Set<WorkKind> HANDOVER_KINDS =
      EnumSet.of(WorkKind.CUSTOMER, WorkKind.PROPERTY, WorkKind.TASK);
  static final String RECEIVED_MESSAGE = "대표가 진행 중인 업무를 인계했습니다. 담당 목록에서 새로 받은 고객, 매물, 업무를 확인해 주세요.";
  static final String RELEASED_MESSAGE = "맡고 있던 진행 중인 업무가 다른 구성원에게 인계됐습니다.";

  private final MembershipRecordRepository repository;
  private final MemberWorkHandoverService workHandoverService;
  private final OfficeMembershipLock officeLock;
  private final IdempotentRequests idempotentRequests;
  private final NotificationPublisher notificationPublisher;
  private final Clock clock;
  private final CoOwnerAccess coOwners;

  public WorkHandoverCommandService(
      MembershipRecordRepository repository,
      MemberWorkHandoverService workHandoverService,
      OfficeMembershipLock officeLock,
      IdempotentRequests idempotentRequests,
      NotificationPublisher notificationPublisher,
      Clock clock,
      CoOwnerAccess coOwners) {
    this.repository = repository;
    this.workHandoverService = workHandoverService;
    this.officeLock = officeLock;
    this.idempotentRequests = idempotentRequests;
    this.notificationPublisher = notificationPublisher;
    this.clock = clock;
    this.coOwners = coOwners;
  }

  @Transactional
  public WorkHandoverResult handOver(
      StaffPrincipal owner, Long fromMembershipId, JsonNode body, String idempotencyKey) {
    CustomerInput.requireObject(body, KEYS);
    Long toMembershipId = CustomerInput.requiredLong(body, "toMembershipId");
    Set<WorkKind> kinds = parseKinds(body);
    if (fromMembershipId.equals(toMembershipId)) {
      throw CustomerInput.invalid(
          "toMembershipId", FieldErrorCode.NOT_ALLOWED, "같은 구성원에게는 넘길 수 없습니다.");
    }
    officeLock.lockExclusive(owner.officeId());
    Row caller = repository.find(owner.membershipId()).orElse(null);
    if (caller == null
        || caller.officeId() != owner.officeId()
        || caller.status() != OfficeMembershipStatus.APPROVED
        || (caller.role() != OfficeMembershipRole.OWNER && !coOwners.managesStaff(owner))) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    return idempotentRequests.execute(
        owner,
        "POST /api/offices/current/memberships/" + fromMembershipId + "/work-handover",
        idempotencyKey,
        body,
        WorkHandoverResult.class,
        200,
        () -> run(owner, fromMembershipId, toMembershipId, kinds));
  }

  private WorkHandoverResult run(
      StaffPrincipal owner, Long fromMembershipId, Long toMembershipId, Set<WorkKind> kinds) {
    Row from = inOffice(owner, fromMembershipId);
    Row to = inOffice(owner, toMembershipId);
    coOwners.requireManageable(owner, fromMembershipId);
    if (owner.role() != StaffRole.OWNER && from.role() == OfficeMembershipRole.OWNER) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    if (from.status() != OfficeMembershipStatus.APPROVED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (to.status() != OfficeMembershipStatus.APPROVED
        || to.role() == OfficeMembershipRole.DEPUTY) {
      throw CustomerInput.invalid(
          "toMembershipId", FieldErrorCode.NOT_ALLOWED, "승인된 대표 또는 중개사에게만 넘길 수 있습니다.");
    }
    Instant now = clock.instant();
    Map<WorkKind, Integer> changed =
        workHandoverService.handOverDesignated(
            owner.officeId(), from.id(), to.id(), owner.membershipId(), kinds, now);
    Map<String, Integer> summary = new LinkedHashMap<>();
    changed.forEach((kind, count) -> summary.put(kind.name(), count));
    int total = changed.values().stream().mapToInt(Integer::intValue).sum();
    if (total > 0) {
      notifyMember(owner, to.id(), RECEIVED_MESSAGE);
      notifyMember(owner, from.id(), RELEASED_MESSAGE);
    }
    return new WorkHandoverResult(
        from.id(),
        to.id(),
        summary,
        workHandoverService.countOpenContracts(owner.officeId(), from.id()),
        workHandoverService.countOpen(WorkKind.VISIT, owner.officeId(), from.id()));
  }

  private void notifyMember(StaffPrincipal owner, long membershipId, String message) {
    if (membershipId == owner.membershipId()) {
      return;
    }
    notificationPublisher.publishToMembership(
        membershipId,
        new Notice(owner.officeId(), null, "ASSIGNEE_CHANGED", message, "NONE", null));
  }

  private Row inOffice(StaffPrincipal owner, Long membershipId) {
    return repository
        .find(membershipId)
        .filter(found -> found.officeId() == owner.officeId())
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private static Set<WorkKind> parseKinds(JsonNode body) {
    if (CustomerInput.isNull(body, "kinds")) {
      return EnumSet.copyOf(HANDOVER_KINDS);
    }
    JsonNode node = body.get("kinds");
    if (!node.isArray() || node.size() == 0) {
      throw CustomerInput.invalid("kinds", FieldErrorCode.TYPE_MISMATCH, "비어 있지 않은 배열이어야 합니다.");
    }
    Set<WorkKind> kinds = EnumSet.noneOf(WorkKind.class);
    for (int i = 0; i < node.size(); i++) {
      JsonNode item = node.get(i);
      WorkKind kind = null;
      if (item.isString()) {
        try {
          kind = WorkKind.valueOf(item.asString().strip().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
          kind = null;
        }
      }
      if (kind == null || !HANDOVER_KINDS.contains(kind)) {
        throw CustomerInput.invalid(
            "kinds", FieldErrorCode.NOT_ALLOWED, "CUSTOMER, PROPERTY, TASK 중에서 골라 주세요.");
      }
      kinds.add(kind);
    }
    return kinds;
  }
}
