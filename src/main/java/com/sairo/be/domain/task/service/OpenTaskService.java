package com.sairo.be.domain.task.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.home.dto.response.TaskResponse;
import com.sairo.be.domain.home.service.TaskService;
import com.sairo.be.domain.task.dto.response.OpenTaskResponses.OpenTask;
import com.sairo.be.domain.task.dto.response.OpenTaskResponses.OpenTaskList;
import com.sairo.be.domain.task.dto.response.OpenTaskResponses.OpenTaskState;
import com.sairo.be.domain.task.repository.OpenTaskRepository;
import com.sairo.be.domain.task.repository.OpenTaskRepository.Row;
import com.sairo.be.domain.task.repository.OpenTaskRepository.State;
import com.sairo.be.domain.task.repository.WorkRepository;
import com.sairo.be.domain.task.repository.WorkRepository.Member;
import com.sairo.be.domain.task.repository.WorkRepository.Target;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.WorkAssignmentEvents;
import com.sairo.be.global.support.WorkHandoffSwitch;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@Profile("!migrate")
@Service
public class OpenTaskService {

  private static final String TASK = "TASK";
  private static final String TAKEN_MESSAGE = "올려 둔 업무를 다른 구성원이 맡았습니다.";
  private static final String PUT_BACK_MESSAGE = "맡았던 업무가 다시 올라왔습니다.";
  private static final Set<String> CREATE_KEYS =
      Set.of("title", "dueDate", "dueTime", "relatedCustomerId", "relatedPropertyId", "memo");

  private final OpenTaskRepository repository;
  private final WorkRepository workRepository;
  private final WorkAssignmentEvents events;
  private final TaskService taskService;
  private final OfficeMembershipLock officeLock;
  private final IdempotentRequests idempotentRequests;
  private final NotificationPublisher notificationPublisher;
  private final MemberDisplayNames displayNames;
  private final WorkHandoffSwitch handoff;
  private final Clock clock;

  public OpenTaskService(
      OpenTaskRepository repository,
      WorkRepository workRepository,
      WorkAssignmentEvents events,
      TaskService taskService,
      OfficeMembershipLock officeLock,
      IdempotentRequests idempotentRequests,
      NotificationPublisher notificationPublisher,
      MemberDisplayNames displayNames,
      WorkHandoffSwitch handoff,
      Clock clock) {
    this.repository = repository;
    this.workRepository = workRepository;
    this.events = events;
    this.taskService = taskService;
    this.officeLock = officeLock;
    this.idempotentRequests = idempotentRequests;
    this.notificationPublisher = notificationPublisher;
    this.displayNames = displayNames;
    this.handoff = handoff;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public OpenTaskList list(StaffPrincipal principal, String cursor, Integer size) {
    handoff.requireEnabled();
    int limit = PageQuery.of(null, size).size();
    Long before = WorkInput.idCursor(cursor);
    List<Row> rows = repository.waiting(principal.officeId(), before, limit + 1);
    boolean hasNext = rows.size() > limit;
    List<Row> page = hasNext ? rows.subList(0, limit) : rows;
    Map<Long, String> names =
        displayNames.names(principal.officeId(), page.stream().map(Row::openedBy).toList());
    return new OpenTaskList(
        page.stream()
            .map(
                row ->
                    new OpenTask(
                        row.id(),
                        row.title(),
                        row.dueDate(),
                        row.dueTime() == null ? null : row.dueTime().toString(),
                        row.customerId(),
                        row.customerName(),
                        row.propertyId(),
                        row.propertyName(),
                        row.openedBy(),
                        names.get(row.openedBy()),
                        TimeRules.toDisplayOffset(row.openedAt()),
                        row.version()))
            .toList(),
        hasNext ? String.valueOf(page.getLast().id()) : null,
        hasNext);
  }

  @Transactional
  public OpenTaskState create(StaffPrincipal principal, String idempotencyKey, JsonNode body) {
    handoff.requireEnabled();
    CustomerInput.requireObject(body, CREATE_KEYS);
    caller(principal);
    return idempotentRequests.execute(
        principal,
        "POST /api/tasks/open",
        idempotencyKey,
        body,
        OpenTaskState.class,
        201,
        () -> {
          ObjectNode taskBody = (ObjectNode) body.deepCopy();
          taskBody.put("assigneeMembershipId", principal.membershipId());
          TaskResponse task = taskService.create(principal, taskBody);
          open(principal, task.taskId(), principal.membershipId(), clock.instant());
          return new OpenTaskState(task.taskId(), "OPEN", principal.membershipId(), task.version());
        });
  }

  @Transactional
  public OpenTaskState open(StaffPrincipal principal, Long taskId, long version) {
    handoff.requireEnabled();
    Member caller = caller(principal);
    Target target = lock(principal, taskId);
    requireVersion(target, version);
    requireHolder(principal, caller, target);
    if (waiting(principal, taskId, target) != null
        || workRepository.isShared(principal.officeId(), TASK, taskId)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant now = clock.instant();
    open(principal, taskId, target.assignee(), now);
    return assign(principal, taskId, target.assignee(), target, "OPEN", now);
  }

  @Transactional
  public OpenTaskState close(StaffPrincipal principal, Long taskId, long version) {
    handoff.requireEnabled();
    Member caller = caller(principal);
    Target target = lock(principal, taskId);
    requireVersion(target, version);
    requireHolder(principal, caller, target);
    if (waiting(principal, taskId, target) == null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    repository.close(taskId);
    return assign(principal, taskId, target.assignee(), target, "CLOSED", clock.instant());
  }

  @Transactional
  public OpenTaskState take(
      StaffPrincipal principal, Long taskId, long version, String idempotencyKey) {
    handoff.requireEnabled();
    caller(principal);
    return idempotentRequests.execute(
        principal,
        "POST /api/tasks/" + taskId + "/take#" + version,
        idempotencyKey,
        null,
        OpenTaskState.class,
        200,
        () -> doTake(principal, taskId, version));
  }

  private OpenTaskState doTake(StaffPrincipal principal, long taskId, long version) {
    Target target = lock(principal, taskId);
    State state = repository.find(principal.officeId(), taskId).orElse(null);
    if (state != null && state.claimedBy() != null) {
      throw new BusinessException(ErrorCode.TASK_ALREADY_CLAIMED);
    }
    if (state == null
        || target.assignee() != state.openedBy()
        || workRepository.isShared(principal.officeId(), TASK, taskId)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    requireVersion(target, version);
    Instant now = clock.instant();
    long event =
        recordChange(principal, taskId, "CLAIM", target.assignee(), principal.membershipId(), now);
    repository.claim(taskId, principal.membershipId(), event, now);
    notify(principal, state.openedBy(), TAKEN_MESSAGE);
    return assign(principal, taskId, principal.membershipId(), target, "CLAIMED", now);
  }

  @Transactional
  public OpenTaskState putBack(StaffPrincipal principal, Long taskId, long version) {
    handoff.requireEnabled();
    Member caller = caller(principal);
    Target target = lock(principal, taskId);
    State state = repository.find(principal.officeId(), taskId).orElse(null);
    if (state == null || !target.assignee().equals(state.claimedBy())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    requireVersion(target, version);
    requireHolder(principal, caller, target);
    long back =
        workRepository
            .member(principal.officeId(), state.openedBy())
            .filter(Member::approved)
            .map(Member::id)
            .orElse(principal.membershipId());
    Instant now = clock.instant();
    recordChange(principal, taskId, "RECALL", target.assignee(), back, now);
    open(principal, taskId, back, now);
    notify(principal, back, PUT_BACK_MESSAGE);
    return assign(principal, taskId, back, target, "OPEN", now);
  }

  private void open(StaffPrincipal principal, long taskId, long openedBy, Instant now) {
    repository.open(
        principal.officeId(),
        taskId,
        openedBy,
        events.latestId(principal.officeId(), TASK, taskId),
        now);
  }

  private State waiting(StaffPrincipal principal, long taskId, Target target) {
    return repository
        .find(principal.officeId(), taskId)
        .filter(state -> state.claimedBy() == null && target.assignee() == state.openedBy())
        .orElse(null);
  }

  private OpenTaskState assign(
      StaffPrincipal principal,
      long taskId,
      long assignee,
      Target target,
      String state,
      Instant now) {
    workRepository.setAssignee(principal.officeId(), TASK, taskId, assignee, now);
    return new OpenTaskState(taskId, state, assignee, target.version() + 1);
  }

  private long recordChange(
      StaffPrincipal principal, long taskId, String action, long from, long to, Instant now) {
    return events.recordAssignment(
        principal.officeId(), TASK, taskId, action, from, to, principal.membershipId(), now);
  }

  private Target lock(StaffPrincipal principal, long taskId) {
    Target target =
        workRepository
            .lock(principal.officeId(), TASK, taskId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (target.blocked()) {
      throw new BusinessException(ErrorCode.AUTO_TASK_IMMUTABLE);
    }
    if (!target.open()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return target;
  }

  private static void requireVersion(Target target, long version) {
    if (target.version() != version) {
      throw BusinessException.versionConflict(target.version());
    }
  }

  private static void requireHolder(StaffPrincipal principal, Member caller, Target target) {
    if (!"OWNER".equals(caller.role()) && !principal.membershipId().equals(target.assignee())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private Member caller(StaffPrincipal principal) {
    officeLock.lockShared(principal.officeId());
    return workRepository
        .member(principal.officeId(), principal.membershipId())
        .filter(Member::agentOrOwner)
        .orElseThrow(() -> new BusinessException(ErrorCode.FORBIDDEN));
  }

  private void notify(StaffPrincipal principal, long membershipId, String message) {
    if (membershipId == principal.membershipId()) {
      return;
    }
    notificationPublisher.publishToMembership(
        membershipId,
        new Notice(principal.officeId(), null, "ASSIGNEE_CHANGED", message, "NONE", null));
  }
}
