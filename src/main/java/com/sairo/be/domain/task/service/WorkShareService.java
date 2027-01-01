package com.sairo.be.domain.task.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.home.dto.response.TaskResponse;
import com.sairo.be.domain.home.service.TaskService;
import com.sairo.be.domain.task.dto.response.WorkResponses.SharedMember;
import com.sairo.be.domain.task.dto.response.WorkResponses.SharedTaskResult;
import com.sairo.be.domain.task.dto.response.WorkResponses.SharesResult;
import com.sairo.be.domain.task.repository.WorkRepository;
import com.sairo.be.domain.task.repository.WorkRepository.Member;
import com.sairo.be.domain.task.repository.WorkRepository.Target;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.WorkAssignmentEvents;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@Profile("!migrate")
@Service
public class WorkShareService {

  static final String SHARED_MESSAGE = "공동 담당으로 지정됐습니다.";
  private static final Set<String> SHARES_KEYS =
      Set.of("membershipIds", "expectedMembershipIds", "editableMembershipIds");
  private static final Set<String> SHARED_TASK_KEYS =
      Set.of(
          "title",
          "dueDate",
          "dueTime",
          "relatedCustomerId",
          "relatedPropertyId",
          "memo",
          "participantMembershipIds");

  private final WorkRepository repository;
  private final WorkAssignmentEvents events;
  private final OfficeMembershipLock officeLock;
  private final IdempotentRequests idempotentRequests;
  private final NotificationPublisher notificationPublisher;
  private final MemberDisplayNames displayNames;
  private final TaskService taskService;
  private final Clock clock;

  public WorkShareService(
      WorkRepository repository,
      WorkAssignmentEvents events,
      OfficeMembershipLock officeLock,
      IdempotentRequests idempotentRequests,
      NotificationPublisher notificationPublisher,
      MemberDisplayNames displayNames,
      TaskService taskService,
      Clock clock) {
    this.repository = repository;
    this.events = events;
    this.officeLock = officeLock;
    this.idempotentRequests = idempotentRequests;
    this.notificationPublisher = notificationPublisher;
    this.displayNames = displayNames;
    this.taskService = taskService;
    this.clock = clock;
  }

  @Transactional
  public SharesResult replaceShares(
      StaffPrincipal principal, String rawType, Long targetId, JsonNode body) {
    String type = WorkInput.type(rawType);
    CustomerInput.requireObject(body, SHARES_KEYS);
    List<Long> desired = WorkInput.longs(body, "membershipIds", false);
    List<Long> expected = WorkInput.expectedShareMembers(body);
    officeLock.lockShared(principal.officeId());
    Member caller = requireCaller(principal);
    Target target =
        repository
            .lock(principal.officeId(), type, targetId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (target.blocked()) {
      throw new BusinessException(
          "TASK".equals(type) ? ErrorCode.AUTO_TASK_IMMUTABLE : ErrorCode.INVALID_TRANSITION);
    }
    if (!target.open()) {
      throw new BusinessException(
          switch (type) {
            case "CUSTOMER" -> ErrorCode.CUSTOMER_ARCHIVED;
            case "PROPERTY" -> ErrorCode.PROPERTY_ARCHIVED;
            default -> ErrorCode.INVALID_TRANSITION;
          });
    }
    List<Long> current = repository.shareMembers(principal.officeId(), type, targetId);
    boolean delegated =
        !"OWNER".equals(caller.role()) && !principal.membershipId().equals(target.assignee());
    if (delegated && !current.contains(caller.id())) {
      if (!"TASK".equals(type)
          || repository.sharedTaskDenied(principal.officeId(), targetId, caller.id())) {
        throw new BusinessException(ErrorCode.FORBIDDEN);
      }
      if (current.isEmpty()
          && events
              .current(principal.officeId(), type, targetId, target.assignee())
              .filter(a -> principal.membershipId().equals(a.actorMembershipId()))
              .isEmpty()) {
        throw new BusinessException(ErrorCode.FORBIDDEN);
      }
    }
    if (!Set.copyOf(current).equals(Set.copyOf(expected))) {
      throw new BusinessException(ErrorCode.VERSION_CONFLICT);
    }
    // 선점과 같은 업무 행을 잠근 뒤 검사한다. 선점자의 반납 또는 재배정이 먼저여야 한다.
    if ("TASK".equals(type)
        && current.contains(target.assignee())
        && !desired.contains(target.assignee())
        && events
            .current(principal.officeId(), type, targetId, target.assignee())
            .filter(a -> "CLAIM".equals(a.action()))
            .isPresent()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (!"TASK".equals(type)
        && delegated
        && current.stream()
            .anyMatch(id -> !id.equals(principal.membershipId()) && !desired.contains(id))) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    requireShareable(principal, desired);
    Set<Long> editorsNow =
        repository
            .shareEditors(principal.officeId(), type, List.of(targetId))
            .getOrDefault(targetId, Set.of());
    Set<Long> editors = editors(body, desired, editorsNow);
    Instant now = clock.instant();
    List<Long> added = new ArrayList<>();
    List<Long> removed = new ArrayList<>();
    for (Long member : desired) {
      if (!current.contains(member)) {
        repository.insertShare(
            principal.officeId(),
            type,
            targetId,
            member,
            principal.membershipId(),
            editors.contains(member),
            now);
        events.recordShare(
            principal.officeId(), type, targetId, "SHARE", member, principal.membershipId(), now);
        added.add(member);
      } else if (editors.contains(member) != editorsNow.contains(member)) {
        repository.deleteShare(principal.officeId(), type, targetId, member);
        repository.insertShare(
            principal.officeId(),
            type,
            targetId,
            member,
            principal.membershipId(),
            editors.contains(member),
            now);
      }
    }
    for (Long member : current) {
      if (!desired.contains(member)) {
        repository.deleteShare(principal.officeId(), type, targetId, member);
        events.recordShare(
            principal.officeId(), type, targetId, "UNSHARE", member, principal.membershipId(), now);
        removed.add(member);
      }
    }
    if (!desired.isEmpty()) {
      repository.endOpen(type, targetId);
    }
    added.stream()
        .filter(member -> !member.equals(principal.membershipId()))
        .forEach(member -> notifyShared(principal, member, type, targetId));
    return new SharesResult(
        type,
        targetId,
        members(principal, desired, editors),
        added,
        removed,
        desired.stream().filter(editors::contains).toList());
  }

  private static Set<Long> editors(JsonNode body, List<Long> desired, Set<Long> current) {
    if (CustomerInput.isNull(body, "editableMembershipIds")) {
      return current.stream().filter(desired::contains).collect(Collectors.toSet());
    }
    List<Long> requested = WorkInput.longs(body, "editableMembershipIds", false);
    if (!desired.containsAll(requested)) {
      throw CustomerInput.invalid(
          "editableMembershipIds", FieldErrorCode.NOT_ALLOWED, "membershipIds에 있는 구성원만 보낼 수 있습니다.");
    }
    return Set.copyOf(requested);
  }

  @Transactional
  public SharedTaskResult createSharedTask(
      StaffPrincipal principal, String idempotencyKey, JsonNode body) {
    CustomerInput.requireObject(body, SHARED_TASK_KEYS);
    List<Long> participants = WorkInput.longs(body, "participantMembershipIds", true);
    officeLock.lockShared(principal.officeId());
    requireCaller(principal);
    return idempotentRequests.execute(
        principal,
        "POST /api/tasks/shared",
        idempotencyKey,
        body,
        SharedTaskResult.class,
        201,
        () -> createShared(principal, body, participants));
  }

  private SharedTaskResult createShared(
      StaffPrincipal principal, JsonNode body, List<Long> participants) {
    requireShareable(principal, participants);
    ObjectNode taskBody = (ObjectNode) body.deepCopy();
    taskBody.remove("participantMembershipIds");
    taskBody.put("assigneeMembershipId", principal.membershipId());
    TaskResponse task = taskService.create(principal, taskBody);
    Set<Long> all = new LinkedHashSet<>();
    all.add(principal.membershipId());
    all.addAll(participants);
    Instant now = clock.instant();
    for (Long member : all) {
      repository.insertShare(
          principal.officeId(),
          "TASK",
          task.taskId(),
          member,
          principal.membershipId(),
          false,
          now);
      events.recordShare(
          principal.officeId(),
          "TASK",
          task.taskId(),
          "SHARE",
          member,
          principal.membershipId(),
          now);
      if (!member.equals(principal.membershipId())) {
        notifyShared(principal, member, "TASK", task.taskId());
      }
    }
    return new SharedTaskResult(task.withoutImportance(), List.copyOf(all));
  }

  private void requireShareable(StaffPrincipal principal, List<Long> members) {
    for (Long member : members) {
      Member found =
          repository
              .member(principal.officeId(), member)
              .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
      if (!found.agentOrOwner()) {
        throw CustomerInput.invalid(
            "membershipIds", FieldErrorCode.NOT_ALLOWED, "승인된 대표 또는 중개사만 공동 담당으로 지정할 수 있습니다.");
      }
    }
  }

  private List<SharedMember> members(StaffPrincipal principal, List<Long> ids, Set<Long> editors) {
    Map<Long, String> names = displayNames.names(principal.officeId(), ids);
    return ids.stream()
        .map(id -> new SharedMember(id, names.get(id), editors.contains(id)))
        .toList();
  }

  private void notifyShared(StaffPrincipal principal, Long member, String type, long targetId) {
    boolean typed = !"TASK".equals(type);
    notificationPublisher.publishToMembership(
        member,
        new Notice(
            principal.officeId(),
            null,
            "ASSIGNEE_CHANGED",
            SHARED_MESSAGE,
            typed ? type : "NONE",
            typed ? targetId : null));
  }

  private Member requireCaller(StaffPrincipal principal) {
    return repository
        .member(principal.officeId(), principal.membershipId())
        .filter(member -> member.matchesCaller(principal))
        .orElseThrow(() -> new BusinessException(ErrorCode.FORBIDDEN));
  }
}
