package com.sairo.be.domain.task.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.task.dto.response.WorkResponses.ChangeItem;
import com.sairo.be.domain.task.dto.response.WorkResponses.ChangeResult;
import com.sairo.be.domain.task.dto.response.WorkResponses.ConflictItem;
import com.sairo.be.domain.task.repository.WorkRepository;
import com.sairo.be.domain.task.repository.WorkRepository.Member;
import com.sairo.be.domain.task.repository.WorkRepository.Target;
import com.sairo.be.domain.task.service.WorkInput.Ref;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.WorkAssignmentEvents;
import com.sairo.be.global.support.WorkAssignmentEvents.Attribution;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class WorkAssignmentService {

  static final String ASSIGNED_MESSAGE = "담당 업무가 새로 배정됐습니다.";
  static final String RECALLED_FROM_MESSAGE = "배정됐던 업무가 회수됐습니다.";
  static final String RECALLED_TO_MESSAGE = "회수된 업무가 담당으로 돌아왔습니다.";
  static final String CLAIMED_MESSAGE = "공유 업무를 다른 구성원이 맡았습니다.";
  private static final Set<String> REASSIGN_KEYS = Set.of("toMembershipId", "items");
  private static final Set<String> RECALL_KEYS = Set.of("items");

  private final WorkRepository repository;
  private final WorkAssignmentEvents events;
  private final OfficeMembershipLock officeLock;
  private final IdempotentRequests idempotentRequests;
  private final NotificationPublisher notificationPublisher;
  private final RecordScope recordScope;
  private final Clock clock;

  public WorkAssignmentService(
      WorkRepository repository,
      WorkAssignmentEvents events,
      OfficeMembershipLock officeLock,
      IdempotentRequests idempotentRequests,
      NotificationPublisher notificationPublisher,
      RecordScope recordScope,
      Clock clock) {
    this.repository = repository;
    this.events = events;
    this.officeLock = officeLock;
    this.idempotentRequests = idempotentRequests;
    this.notificationPublisher = notificationPublisher;
    this.recordScope = recordScope;
    this.clock = clock;
  }

  @Transactional
  public ChangeResult reassign(StaffPrincipal principal, String idempotencyKey, JsonNode body) {
    CustomerInput.requireObject(body, REASSIGN_KEYS);
    Long to = CustomerInput.requiredLong(body, "toMembershipId");
    List<Ref> items = WorkInput.items(body, true);
    officeLock.lockShared(principal.officeId());
    Member caller = requireCaller(principal);
    return idempotentRequests.execute(
        principal,
        "POST /api/work/reassign",
        idempotencyKey,
        body,
        ChangeResult.class,
        200,
        () -> doReassign(principal, caller, to, items));
  }

  @Transactional
  public ChangeResult recall(StaffPrincipal principal, String idempotencyKey, JsonNode body) {
    CustomerInput.requireObject(body, RECALL_KEYS);
    List<Ref> items = WorkInput.items(body, true);
    officeLock.lockShared(principal.officeId());
    Member caller = requireCaller(principal);
    return idempotentRequests.execute(
        principal,
        "POST /api/work/recall",
        idempotencyKey,
        body,
        ChangeResult.class,
        200,
        () -> doRecall(principal, caller, items));
  }

  @Transactional
  public ChangeResult claim(
      StaffPrincipal principal, Long taskId, long expectedVersion, String idempotencyKey) {
    officeLock.lockShared(principal.officeId());
    requireCaller(principal);
    return idempotentRequests.execute(
        principal,
        "POST /api/tasks/" + taskId + "/claim#" + expectedVersion,
        idempotencyKey,
        null,
        ChangeResult.class,
        200,
        () -> doClaim(principal, taskId, expectedVersion));
  }

  @Transactional
  public boolean assignInBulk(
      StaffPrincipal principal,
      String type,
      long id,
      long version,
      long to,
      boolean onlyUnassigned) {
    officeLock.lockShared(principal.officeId());
    Member caller = requireCaller(principal);
    if (!eligible(principal.officeId(), to, type)) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    Target target = lockUsable(principal, new Ref(type, id, version));
    requireAssignmentAuthority(principal, caller, type, id, target);
    if (target.assignee() != null && (onlyUnassigned || target.assignee() == to)) {
      return false;
    }
    Instant now = clock.instant();
    repository.setAssignee(principal.officeId(), type, id, to, now);
    events.recordAssignment(
        principal.officeId(),
        type,
        id,
        "ASSIGN",
        target.assignee(),
        to,
        principal.membershipId(),
        now);
    return true;
  }

  private void requireAssignmentAuthority(
      StaffPrincipal principal, Member caller, String type, long id, Target target) {
    if (!mayAssign(principal, caller, type, id, target)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private boolean mayAssign(
      StaffPrincipal principal, Member caller, String type, long id, Target target) {
    return "OWNER".equals(caller.role())
        || principal.membershipId().equals(target.assignee())
        || ("TASK".equals(type)
            && !repository.sharedTaskDenied(principal.officeId(), id, caller.id()));
  }

  private ChangeResult doReassign(
      StaffPrincipal principal, Member caller, Long to, List<Ref> items) {
    Member recipient =
        repository
            .member(principal.officeId(), to)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    boolean needsAgent = items.stream().anyMatch(ref -> !"TASK".equals(ref.type()));
    if (!recipient.approved() || (needsAgent && !recipient.agentOrOwner())) {
      throw CustomerInput.invalid(
          "toMembershipId", FieldErrorCode.NOT_ALLOWED, "같은 사무소의 승인된 구성원에게만 배정할 수 있습니다.");
    }
    Instant now = clock.instant();
    List<ChangeItem> result = new ArrayList<>();
    int changed = 0;
    for (int i = 0; i < items.size(); i++) {
      Ref ref = items.get(i);
      Target target;
      try {
        target = lockUsable(principal, ref);
      } catch (BusinessException e) {
        throw withConflicts(principal, caller, items.subList(i, items.size()), e);
      }
      requireAssignmentAuthority(principal, caller, ref.type(), ref.id(), target);
      if (to.equals(target.assignee())) {
        result.add(item(ref, target.assignee(), to, target.version(), false));
        continue;
      }
      repository.setAssignee(principal.officeId(), ref.type(), ref.id(), to, now);
      repository.endOpen(ref.type(), ref.id());
      events.recordAssignment(
          principal.officeId(),
          ref.type(),
          ref.id(),
          "ASSIGN",
          target.assignee(),
          to,
          principal.membershipId(),
          now);
      result.add(item(ref, target.assignee(), to, target.version() + 1, true));
      changed++;
    }
    if (changed > 0) {
      notify(principal, to, ASSIGNED_MESSAGE);
    }
    return new ChangeResult(changed, items.size() - changed, result);
  }

  private BusinessException withConflicts(
      StaffPrincipal principal, Member caller, List<Ref> items, BusinessException first) {
    if (!isConflict(first)) {
      return first;
    }
    List<ConflictItem> found = new ArrayList<>();
    int hidden = 0;
    for (Ref ref : items) {
      try {
        lockUsable(principal, ref);
      } catch (BusinessException e) {
        if (!isConflict(e)) {
          continue;
        }
        if (repository
            .lock(principal.officeId(), ref.type(), ref.id())
            .filter(target -> mayAssign(principal, caller, ref.type(), ref.id(), target))
            .isPresent()) {
          found.add(conflict(ref, e));
        } else {
          hidden++;
        }
      }
    }
    Map<String, Set<Long>> visible = new HashMap<>();
    found.stream()
        .collect(
            Collectors.groupingBy(
                ConflictItem::targetType,
                Collectors.mapping(ConflictItem::targetId, Collectors.toSet())))
        .forEach(
            (type, ids) ->
                visible.put(
                    type, recordScope.visible(principal, RecordScope.Target.valueOf(type), ids)));
    List<ConflictItem> shown =
        found.stream()
            .filter(item -> visible.get(item.targetType()).contains(item.targetId()))
            .toList();
    Map<String, Object> details = new LinkedHashMap<>(first.getDetails());
    if (!found.isEmpty() && !shown.contains(found.getFirst())) {
      details.remove("currentVersion");
    }
    details.put("conflicts", shown);
    details.put("hiddenConflictCount", hidden + found.size() - shown.size());
    return BusinessException.withDetails(first.getErrorCode(), details);
  }

  private static boolean isConflict(BusinessException e) {
    return e.getErrorCode().getStatus() == HttpStatus.CONFLICT;
  }

  private static ConflictItem conflict(Ref ref, BusinessException e) {
    return new ConflictItem(ref.type(), ref.id(), e.getErrorCode().name());
  }

  private ChangeResult doRecall(StaffPrincipal principal, Member caller, List<Ref> items) {
    Instant now = clock.instant();
    List<ChangeItem> result = new ArrayList<>();
    Set<Long> released = new LinkedHashSet<>();
    Set<Long> returned = new LinkedHashSet<>();
    for (Ref ref : items) {
      Target target = lockUsable(principal, ref);
      Attribution attribution =
          events
              .current(principal.officeId(), ref.type(), ref.id(), target.assignee())
              .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
      if ("RECALL".equals(attribution.action())) {
        throw new BusinessException(ErrorCode.INVALID_TRANSITION);
      }
      boolean owner = "OWNER".equals(caller.role());
      if (!owner && !principal.membershipId().equals(attribution.actorMembershipId())) {
        throw new BusinessException(ErrorCode.FORBIDDEN);
      }
      Long destination = recallDestination(principal, ref, attribution, target);
      repository.setAssignee(principal.officeId(), ref.type(), ref.id(), destination, now);
      repository.endOpen(ref.type(), ref.id());
      events.recordAssignment(
          principal.officeId(),
          ref.type(),
          ref.id(),
          "RECALL",
          target.assignee(),
          destination,
          principal.membershipId(),
          now);
      if (!destination.equals(target.assignee())) {
        released.add(target.assignee());
        returned.add(destination);
      }
      result.add(item(ref, target.assignee(), destination, target.version() + 1, true));
    }
    released.forEach(member -> notify(principal, member, RECALLED_FROM_MESSAGE));
    returned.forEach(member -> notify(principal, member, RECALLED_TO_MESSAGE));
    return new ChangeResult(result.size(), 0, result);
  }

  private Long recallDestination(
      StaffPrincipal principal, Ref ref, Attribution attribution, Target target) {
    Long previous = attribution.fromMembershipId();
    if (previous != null
        && ("CLAIM".equals(attribution.action()) || !previous.equals(target.assignee()))
        && eligible(principal.officeId(), previous, ref.type())) {
      return previous;
    }
    if (!principal.membershipId().equals(target.assignee())) {
      return principal.membershipId();
    }
    throw new BusinessException(ErrorCode.INVALID_TRANSITION);
  }

  private ChangeResult doClaim(StaffPrincipal principal, Long taskId, long expectedVersion) {
    Ref ref = new Ref("TASK", taskId, expectedVersion);
    Target target = lockUsable(principal, ref);
    if (!repository.isShared(principal.officeId(), "TASK", taskId)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (!repository.isParticipant(principal.officeId(), "TASK", taskId, principal.membershipId())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    // 최초 공유와 반납 뒤에만 자율 선점을 연다. 공유가 남아 있어도 명시 배정·인계를 덮지 않는다.
    boolean reserved =
        events
            .current(principal.officeId(), "TASK", taskId, target.assignee())
            .map(found -> !"RECALL".equals(found.action()))
            .orElse(false);
    if (reserved) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant now = clock.instant();
    repository.setAssignee(principal.officeId(), "TASK", taskId, principal.membershipId(), now);
    repository.endOpen("TASK", taskId);
    events.recordAssignment(
        principal.officeId(),
        "TASK",
        taskId,
        "CLAIM",
        target.assignee(),
        principal.membershipId(),
        principal.membershipId(),
        now);
    if (!principal.membershipId().equals(target.assignee())) {
      notify(principal, target.assignee(), CLAIMED_MESSAGE);
    }
    return new ChangeResult(
        1,
        0,
        List.of(
            item(ref, target.assignee(), principal.membershipId(), target.version() + 1, true)));
  }

  private Target lockUsable(StaffPrincipal principal, Ref ref) {
    Target target =
        repository
            .lock(principal.officeId(), ref.type(), ref.id())
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (target.blocked()) {
      throw new BusinessException(
          "TASK".equals(ref.type()) ? ErrorCode.AUTO_TASK_IMMUTABLE : ErrorCode.INVALID_TRANSITION);
    }
    if (!target.open()) {
      throw new BusinessException(
          switch (ref.type()) {
            case "CUSTOMER" -> ErrorCode.CUSTOMER_ARCHIVED;
            case "PROPERTY" -> ErrorCode.PROPERTY_ARCHIVED;
            default -> ErrorCode.INVALID_TRANSITION;
          });
    }
    if (target.version() != ref.version()) {
      throw BusinessException.versionConflict(target.version());
    }
    return target;
  }

  private Member requireCaller(StaffPrincipal principal) {
    return repository
        .member(principal.officeId(), principal.membershipId())
        .filter(member -> member.matchesCaller(principal))
        .orElseThrow(() -> new BusinessException(ErrorCode.FORBIDDEN));
  }

  private boolean eligible(Long officeId, Long membershipId, String type) {
    return repository
        .member(officeId, membershipId)
        .filter(member -> "TASK".equals(type) ? member.approved() : member.agentOrOwner())
        .isPresent();
  }

  private void notify(StaffPrincipal principal, Long membershipId, String message) {
    if (membershipId == null || membershipId.equals(principal.membershipId())) {
      return;
    }
    notificationPublisher.publishToMembership(
        membershipId,
        new Notice(principal.officeId(), null, "ASSIGNEE_CHANGED", message, "NONE", null));
  }

  private static ChangeItem item(
      Ref ref, Long previous, Long assignee, long version, boolean changed) {
    return new ChangeItem(ref.type(), ref.id(), previous, assignee, version, changed);
  }
}
