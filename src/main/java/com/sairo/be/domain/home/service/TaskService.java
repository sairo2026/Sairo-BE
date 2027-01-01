package com.sairo.be.domain.home.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.home.dto.response.TaskListItem;
import com.sairo.be.domain.home.dto.response.TaskResponse;
import com.sairo.be.domain.home.dto.response.TaskSliceResponse;
import com.sairo.be.domain.home.entity.NotificationTargetType;
import com.sairo.be.domain.home.entity.NotificationType;
import com.sairo.be.domain.home.entity.TaskImportance;
import com.sairo.be.domain.home.entity.TaskKind;
import com.sairo.be.domain.home.entity.TaskSourceType;
import com.sairo.be.domain.home.entity.TaskStatus;
import com.sairo.be.domain.home.repository.TaskRepository;
import com.sairo.be.domain.home.repository.TaskRepository.DuePosition;
import com.sairo.be.domain.home.repository.TaskRepository.DueRange;
import com.sairo.be.domain.home.repository.TaskRepository.ListFilter;
import com.sairo.be.domain.home.repository.TaskRepository.SliceOrder;
import com.sairo.be.domain.home.repository.TaskRepository.TaskAttribution;
import com.sairo.be.domain.home.repository.TaskRepository.TaskListRow;
import com.sairo.be.domain.home.repository.TaskRepository.TaskRow;
import com.sairo.be.domain.home.repository.TaskRepository.TaskValues;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.port.AssistantAssignments;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.security.scope.RecordScope.Level;
import com.sairo.be.global.security.scope.RecordScope.Target;
import com.sairo.be.global.security.scope.RecordScopeSql;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.InputRules;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import com.sairo.be.global.support.StatusFilter;
import com.sairo.be.global.support.TaskKinds;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.WorkAssignmentEvents;
import com.sairo.be.global.support.WorkHandoffSwitch;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/** 홈 업무 목록·생성·수정·삭제(HOME-02)다. 자동 생성 업무는 완료 처리, 완료 취소, 메모, 중요도만 바꿀 수 있다. */
@Profile("!migrate")
@Service
public class TaskService {

  static final int TITLE_MAX = 200;
  private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");
  private static final Set<String> CREATE_KEYS =
      Set.of(
          "title",
          "assigneeMembershipId",
          "dueDate",
          "dueTime",
          "relatedCustomerId",
          "relatedPropertyId",
          "memo",
          "taskKind",
          "importance");
  private static final Set<String> UPDATE_KEYS =
      Set.of(
          "title",
          "assigneeMembershipId",
          "dueDate",
          "dueTime",
          "relatedCustomerId",
          "relatedPropertyId",
          "memo",
          "status",
          "taskKind",
          "importance");
  private static final Set<String> AUTO_EDITABLE_KEYS = Set.of("status", "memo", "importance");
  static final String ASSIGNED_MESSAGE = "새 업무가 배정됐습니다.";
  static final String REASSIGNED_MESSAGE = "업무 담당자로 지정됐습니다.";

  private final TaskRepository repository;
  private final AssistantAssignments assistantAssignments;
  private final NotificationPublisher notificationPublisher;
  private final OfficeMembershipLock officeLock;
  private final WorkAssignmentEvents assignmentEvents;
  private final MemberDisplayNames displayNames;
  private final RecordScope recordScope;
  private final IdempotentRequests idempotentRequests;
  private final TaskKinds taskKinds;
  private final WorkHandoffSwitch handoff;
  private final boolean createRetry;
  private final Clock clock;

  public TaskService(
      TaskRepository repository,
      AssistantAssignments assistantAssignments,
      NotificationPublisher notificationPublisher,
      OfficeMembershipLock officeLock,
      WorkAssignmentEvents assignmentEvents,
      MemberDisplayNames displayNames,
      RecordScope recordScope,
      IdempotentRequests idempotentRequests,
      TaskKinds taskKinds,
      WorkHandoffSwitch handoff,
      @Value("${sairo.task.create-retry-enabled:false}") boolean createRetry,
      Clock clock) {
    this.repository = repository;
    this.assistantAssignments = assistantAssignments;
    this.notificationPublisher = notificationPublisher;
    this.officeLock = officeLock;
    this.assignmentEvents = assignmentEvents;
    this.displayNames = displayNames;
    this.recordScope = recordScope;
    this.idempotentRequests = idempotentRequests;
    this.taskKinds = taskKinds;
    this.handoff = handoff;
    this.createRetry = createRetry;
    this.clock = clock;
  }

  public PageResponse<TaskListItem> list(
      StaffPrincipal principal, String status, Long assigneeMembershipId, PageQuery page) {
    return list(principal, status, assigneeMembershipId, null, null, null, page);
  }

  @Transactional(readOnly = true)
  public PageResponse<TaskListItem> list(
      StaffPrincipal principal,
      String status,
      Long assigneeMembershipId,
      String sourceType,
      Long relatedCustomerId,
      Long relatedPropertyId,
      PageQuery page) {
    return list(
        principal,
        status,
        assigneeMembershipId,
        sourceType,
        relatedCustomerId,
        relatedPropertyId,
        null,
        null,
        null,
        page);
  }

  @Transactional(readOnly = true)
  public PageResponse<TaskListItem> list(
      StaffPrincipal principal,
      String status,
      Long assigneeMembershipId,
      String sourceType,
      Long relatedCustomerId,
      Long relatedPropertyId,
      String keywordParam,
      String view,
      Long participantMembershipId,
      PageQuery page) {
    ListFilter filter =
        filter(
            principal,
            status,
            assigneeMembershipId,
            sourceType,
            relatedCustomerId,
            relatedPropertyId,
            keywordParam,
            view,
            participantMembershipId);
    long total = repository.count(filter);
    List<TaskListRow> rows = repository.list(filter, page.size(), (long) page.page() * page.size());
    return PageResponse.of(items(principal, rows), page.page(), page.size(), total);
  }

  @Transactional(readOnly = true)
  public TaskListItem get(StaffPrincipal principal, Long taskId) {
    recordScope.require(principal, Target.TASK, taskId, Level.VIEW);
    ListFilter filter = filter(principal, null, null, null, null, null, null, null, null);
    TaskListRow row =
        repository
            .findReadable(filter, taskId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    return items(principal, List.of(row)).getFirst();
  }

  public record SliceCriteria(
      String status,
      Long assigneeMembershipId,
      String sourceType,
      Long relatedCustomerId,
      Long relatedPropertyId,
      String q,
      String view,
      Long participantMembershipId,
      LocalDate dueFrom,
      LocalDate dueTo) {
    @Override
    public String toString() {
      return "SliceCriteria[redacted]";
    }
  }

  @Transactional(readOnly = true)
  public TaskSliceResponse slice(
      StaffPrincipal principal, SliceCriteria criteria, String sort, String cursor, int size) {
    ListFilter filter =
        filter(
            principal,
            criteria.status(),
            criteria.assigneeMembershipId(),
            criteria.sourceType(),
            criteria.relatedCustomerId(),
            criteria.relatedPropertyId(),
            criteria.q(),
            criteria.view(),
            criteria.participantMembershipId());
    if (criteria.dueFrom() != null
        && criteria.dueTo() != null
        && criteria.dueFrom().isAfter(criteria.dueTo())) {
      throw CustomerInput.invalid("dueTo", FieldErrorCode.OUT_OF_RANGE, "종료일이 시작일보다 빠를 수 없습니다.");
    }
    SliceOrder order = sliceOrder(sort);
    List<TaskListRow> rows =
        repository.slice(
            filter,
            new DueRange(criteria.dueFrom(), criteria.dueTo()),
            order,
            decode(cursor, order),
            size + 1);
    boolean hasNext = rows.size() > size;
    List<TaskListRow> shown = hasNext ? rows.subList(0, size) : rows;
    return new TaskSliceResponse(
        items(principal, shown),
        hasNext ? encode(shown.get(size - 1).task(), order) : null,
        hasNext);
  }

  private static SliceOrder sliceOrder(String sort) {
    ListSort parsed =
        ListSort.parse(sort, Map.of("dueDate", "t.due_date", "importance", "t.importance"));
    if (parsed == null) {
      return SliceOrder.DUE_ASC;
    }
    if ("t.importance".equals(parsed.column())) {
      if (!parsed.descending()) {
        throw CustomerInput.invalid("sort", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 정렬입니다.");
      }
      return SliceOrder.IMPORTANCE;
    }
    return parsed.descending() ? SliceOrder.DUE_DESC : SliceOrder.DUE_ASC;
  }

  private static String encode(TaskRow task, SliceOrder order) {
    int second = task.dueTime() == null ? TaskRepository.NO_TIME : task.dueTime().toSecondOfDay();
    return order.code()
        + (order == SliceOrder.IMPORTANCE ? task.importance() : "")
        + "."
        + task.dueDate()
        + "."
        + second
        + "."
        + task.id();
  }

  private static DuePosition decode(String raw, SliceOrder order) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String[] parts = raw.split("\\.", -1);
    if (raw.length() > 60
        || parts.length != 4
        || !parts[0].matches(order.code() + (order == SliceOrder.IMPORTANCE ? "[1-3]" : ""))) {
      throw invalidCursor();
    }
    try {
      int second = Integer.parseInt(parts[2]);
      long id = Long.parseLong(parts[3]);
      if (second < 0 || second > TaskRepository.NO_TIME || id < 1) {
        throw invalidCursor();
      }
      int importance = order == SliceOrder.IMPORTANCE ? Integer.parseInt(parts[0].substring(1)) : 0;
      return new DuePosition(importance, LocalDate.parse(parts[1]), second, id);
    } catch (NumberFormatException | DateTimeException e) {
      throw invalidCursor();
    }
  }

  private static BusinessException invalidCursor() {
    return CustomerInput.invalid("cursor", FieldErrorCode.INVALID_FORMAT, "이동 위치가 올바르지 않습니다.");
  }

  private ListFilter filter(
      StaffPrincipal principal,
      String status,
      Long assigneeMembershipId,
      String sourceType,
      Long relatedCustomerId,
      Long relatedPropertyId,
      String keywordParam,
      String view,
      Long participantMembershipId) {
    String keyword = keyword(keywordParam);
    String viewName = parseView(view);
    Set<TaskStatus> statuses =
        StatusFilter.parse(status, TaskStatus.class, EnumSet.allOf(TaskStatus.class));
    Set<String> sourceTypes =
        sourceType == null || sourceType.isBlank()
            ? null
            : StatusFilter.parse(
                    sourceType, TaskSourceType.class, EnumSet.noneOf(TaskSourceType.class))
                .stream()
                .map(Enum::name)
                .collect(Collectors.toSet());
    boolean deputy = principal.role() == StaffRole.DEPUTY;
    Long assignee = assigneeMembershipId;
    if (deputy) {
      if (assignee != null && !assignee.equals(principal.membershipId())) {
        throw new BusinessException(ErrorCode.FORBIDDEN);
      }
      assignee = principal.membershipId();
      if (participantMembershipId != null
          && !participantMembershipId.equals(principal.membershipId())) {
        throw new BusinessException(ErrorCode.FORBIDDEN);
      }
    }
    return new ListFilter(
        principal.officeId(),
        assignee,
        statuses.stream().map(Enum::name).collect(Collectors.toSet()),
        deputy,
        deputy ? principal.membershipId() : null,
        sourceTypes,
        relatedCustomerId,
        relatedPropertyId,
        keyword,
        viewName,
        participantMembershipId,
        principal.role() == StaffRole.AGENT ? principal.membershipId() : null,
        recordScope.member(principal));
  }

  private List<TaskListItem> items(StaffPrincipal principal, List<TaskListRow> rows) {
    boolean deputy = principal.role() == StaffRole.DEPUTY;
    Map<Long, TaskAttribution> attributions =
        repository.attributions(
            principal.officeId(), rows.stream().map(row -> row.task().id()).toList());
    Set<Long> memberIds = new HashSet<>();
    attributions
        .values()
        .forEach(
            found -> {
              memberIds.add(found.actorMembershipId());
              memberIds.add(found.originMembershipId());
              memberIds.add(found.openedByMembershipId());
              memberIds.add(found.claimedByMembershipId());
            });
    Map<Long, String> names = displayNames.names(principal.officeId(), memberIds);
    return rows.stream()
        .map(row -> listItem(row, attributions.get(row.task().id()), names, !deputy))
        .toList();
  }

  @Transactional
  public TaskResponse create(StaffPrincipal principal, String idempotencyKey, JsonNode body) {
    if (!createRetry) {
      return create(principal, body);
    }
    lockAuthorizedMembership(principal);
    AtomicReference<TaskResponse> created = new AtomicReference<>();
    Long taskId =
        idempotentRequests.execute(
            principal,
            "POST /api/tasks",
            idempotencyKey,
            body,
            Long.class,
            () -> {
              created.set(create(principal, body));
              return created.get().taskId();
            });
    if (created.get() != null) {
      return created.get();
    }
    TaskRow row =
        repository
            .find(principal.officeId(), taskId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (row.version() > 1) {
      get(principal, taskId);
    }
    return response(principal, row);
  }

  @Transactional
  public TaskResponse create(StaffPrincipal principal, JsonNode body) {
    CustomerInput.requireObject(body, CREATE_KEYS);
    String title = title(body);
    Long assignee = CustomerInput.requiredLong(body, "assigneeMembershipId");
    LocalDate dueDate = CustomerInput.requiredDate(body, "dueDate");
    LocalTime dueTime = dueTime(body);
    Long customer = CustomerInput.optionalLong(body, "relatedCustomerId");
    Long property = CustomerInput.optionalLong(body, "relatedPropertyId");
    String memo = memo(body);
    String kind = taskKind(body);
    Integer importance = importance(body);
    lockAuthorizedMembership(principal);
    if (principal.role() == StaffRole.DEPUTY && !assignee.equals(principal.membershipId())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    validateReferences(principal, assignee, customer, property);
    Instant now = clock.instant();
    Long id =
        repository.insert(
            principal.officeId(),
            new TaskValues(
                title,
                assignee,
                dueDate,
                dueTime,
                customer,
                property,
                memo,
                TaskStatus.TODO.name(),
                null,
                kind,
                importance),
            TaskSourceType.MANUAL.name(),
            null,
            now);
    if (!assignee.equals(principal.membershipId())) {
      assignmentEvents.recordAssignment(
          principal.officeId(),
          "TASK",
          id,
          "ASSIGN",
          principal.membershipId(),
          assignee,
          principal.membershipId(),
          now);
    }
    notifyAssignee(principal, assignee, ASSIGNED_MESSAGE);
    return response(principal, repository.find(principal.officeId(), id).orElseThrow());
  }

  @Transactional
  public TaskResponse update(
      StaffPrincipal principal, Long taskId, long expectedVersion, JsonNode body) {
    CustomerInput.requireObject(body, UPDATE_KEYS);
    lockAuthorizedMembership(principal);
    TaskRow task =
        repository
            .lock(principal.officeId(), taskId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    requireTaskAccess(principal, task);
    TaskSourceType source = TaskSourceType.valueOf(task.sourceType());
    TaskStatus current = TaskStatus.valueOf(task.status());
    TaskStatus next =
        body.has("status") ? CustomerInput.requiredEnum(body, "status", TaskStatus.class) : current;
    if (source.isAutomatic()) {
      for (String key : body.propertyNames()) {
        if (!AUTO_EDITABLE_KEYS.contains(key)) {
          throw new BusinessException(ErrorCode.AUTO_TASK_IMMUTABLE);
        }
      }
      if (next != current && !autoTransitionAllowed(current, next)) {
        throw new BusinessException(ErrorCode.AUTO_TASK_IMMUTABLE);
      }
    }
    String title = body.has("title") ? title(body) : task.title();
    Long assignee =
        body.has("assigneeMembershipId")
            ? CustomerInput.requiredLong(body, "assigneeMembershipId")
            : task.assigneeMembershipId();
    LocalDate dueDate =
        body.has("dueDate") ? CustomerInput.requiredDate(body, "dueDate") : task.dueDate();
    LocalTime dueTime = body.has("dueTime") ? dueTime(body) : task.dueTime();
    Long customer =
        body.has("relatedCustomerId")
            ? CustomerInput.optionalLong(body, "relatedCustomerId")
            : task.relatedCustomerId();
    Long property =
        body.has("relatedPropertyId")
            ? CustomerInput.optionalLong(body, "relatedPropertyId")
            : task.relatedPropertyId();
    String memo = body.has("memo") ? memo(body) : task.memo();
    String kind = body.has("taskKind") ? taskKind(body) : task.taskKind();
    Integer importance = importance(body);
    if (principal.role() == StaffRole.DEPUTY && !assignee.equals(principal.membershipId())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    if (task.version() != expectedVersion) {
      throw BusinessException.versionConflict(task.version());
    }
    validateReferences(
        principal,
        assignee.equals(task.assigneeMembershipId()) ? null : assignee,
        changed(customer, task.relatedCustomerId()),
        changed(property, task.relatedPropertyId()));
    Instant now = clock.instant();
    Instant completedAt =
        next == TaskStatus.DONE ? (current == TaskStatus.DONE ? task.completedAt() : now) : null;
    repository.update(
        task.id(),
        new TaskValues(
            title,
            assignee,
            dueDate,
            dueTime,
            customer,
            property,
            memo,
            next.name(),
            completedAt,
            kind,
            importance),
        now);
    if (!assignee.equals(task.assigneeMembershipId())) {
      repository.endOpen(taskId);
      assignmentEvents.recordAssignment(
          principal.officeId(),
          "TASK",
          taskId,
          "ASSIGN",
          task.assigneeMembershipId(),
          assignee,
          principal.membershipId(),
          now);
      notifyAssignee(principal, assignee, REASSIGNED_MESSAGE);
    }
    return response(principal, repository.find(principal.officeId(), taskId).orElseThrow());
  }

  @Transactional
  public void delete(StaffPrincipal principal, Long taskId) {
    lockAuthorizedMembership(principal);
    TaskRow task =
        repository
            .lock(principal.officeId(), taskId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    requireTaskAccess(principal, task);
    if (TaskSourceType.valueOf(task.sourceType()).isAutomatic()) {
      throw new BusinessException(ErrorCode.AUTO_TASK_IMMUTABLE);
    }
    repository.delete(task.id());
  }

  private void lockAuthorizedMembership(StaffPrincipal principal) {
    officeLock.lockShared(principal.officeId());
    if (!repository.isApprovedMemberWithRole(
        principal.officeId(), principal.membershipId(), principal.role().name())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private void notifyAssignee(StaffPrincipal principal, Long assignee, String message) {
    if (assignee.equals(principal.membershipId())) {
      return;
    }
    notificationPublisher.publishToMembership(
        assignee,
        new Notice(
            principal.officeId(),
            null,
            NotificationType.ASSIGNEE_CHANGED.name(),
            message,
            NotificationTargetType.NONE.name(),
            null));
  }

  private static boolean autoTransitionAllowed(TaskStatus current, TaskStatus next) {
    return (current == TaskStatus.TODO && next == TaskStatus.DONE)
        || (current == TaskStatus.DONE && next == TaskStatus.TODO);
  }

  private void requireTaskAccess(StaffPrincipal principal, TaskRow task) {
    if (principal.role() == StaffRole.AGENT
        && "MANUAL".equals(task.sourceType())
        && repository.sharedTaskDenied(principal.officeId(), task.id(), principal.membershipId())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    if (principal.role() != StaffRole.DEPUTY) {
      return;
    }
    if (!task.assigneeMembershipId().equals(principal.membershipId())
        || TaskSourceType.valueOf(task.sourceType()).isContract()) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private void validateReferences(
      StaffPrincipal principal, Long assignee, Long customer, Long property) {
    Long officeId = principal.officeId();
    boolean deputy = principal.role() == StaffRole.DEPUTY;
    if (assignee != null && !repository.isApprovedMember(officeId, assignee)) {
      throw CustomerInput.invalid(
          "assigneeMembershipId", FieldErrorCode.INVALID_VALUE, "같은 사무소의 승인된 구성원이어야 합니다.");
    }
    if (customer != null
        && !(repository.isActiveCustomer(officeId, customer)
            && (!deputy
                || assistantAssignments.isAssignedCustomer(
                    officeId, principal.membershipId(), customer)))) {
      throw CustomerInput.invalid(
          "relatedCustomerId",
          FieldErrorCode.INVALID_VALUE,
          deputy ? "담당 방문 조율의 고객만 연결할 수 있습니다." : "같은 사무소의 고객이어야 합니다.");
    }
    if (property != null
        && !(repository.isActiveProperty(officeId, property)
            && (!deputy
                || assistantAssignments.isAssignedProperty(
                    officeId, principal.membershipId(), property)))) {
      throw CustomerInput.invalid(
          "relatedPropertyId",
          FieldErrorCode.INVALID_VALUE,
          deputy ? "담당 방문 조율의 매물만 연결할 수 있습니다." : "같은 사무소의 매물이어야 합니다.");
    }
  }

  private static Long changed(Long next, Long current) {
    return next == null || next.equals(current) ? null : next;
  }

  private static String title(JsonNode body) {
    return CustomerInput.requiredText(body, "title", TITLE_MAX, false);
  }

  private static String memo(JsonNode body) {
    return CustomerInput.optionalText(body, "memo", InputRules.WORK_MEMO_MAX, false);
  }

  private static LocalTime dueTime(JsonNode body) {
    if (CustomerInput.isNull(body, "dueTime")) {
      return null;
    }
    JsonNode node = body.get("dueTime");
    if (!node.isString()) {
      throw CustomerInput.invalid("dueTime", FieldErrorCode.TYPE_MISMATCH, "문자열이어야 합니다.");
    }
    try {
      return LocalTime.parse(node.asString(), HH_MM);
    } catch (DateTimeParseException e) {
      throw CustomerInput.invalid("dueTime", FieldErrorCode.INVALID_FORMAT, "HH:mm 형식이어야 합니다.");
    }
  }

  static String formatTime(LocalTime time) {
    return time == null ? null : time.format(HH_MM);
  }

  private TaskResponse response(StaffPrincipal principal, TaskRow row) {
    boolean hidden =
        recordScope.member(principal) != null
            && !TaskSourceType.MANUAL.name().equals(row.sourceType())
            && row.relatedPropertyId() != null
            && !recordScope.allows(principal, Target.PROPERTY, row.relatedPropertyId(), Level.VIEW);
    return new TaskResponse(
        row.id(),
        row.officeId(),
        hidden ? RecordScopeSql.hiddenTaskTitle(row.sourceType()) : row.title(),
        row.assigneeMembershipId(),
        row.dueDate(),
        formatTime(row.dueTime()),
        row.relatedCustomerId(),
        row.relatedPropertyId(),
        row.memo(),
        row.status(),
        row.sourceType(),
        row.sourceId(),
        row.completedAt() == null ? null : TimeRules.toDisplayOffset(row.completedAt()),
        TimeRules.toDisplayOffset(row.createdAt()),
        TimeRules.toDisplayOffset(row.updatedAt()),
        row.version(),
        taskKinds.shown(row.taskKind()),
        TaskImportance.nameOf(row.importance()));
  }

  private String taskKind(JsonNode body) {
    if (CustomerInput.isNull(body, "taskKind")) {
      return null;
    }
    String kind = CustomerInput.enumValue(body, "taskKind", TaskKind.class).name();
    if (taskKinds.shown(kind) == null) {
      throw CustomerInput.invalid("taskKind", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
    }
    return kind;
  }

  private static Integer importance(JsonNode body) {
    return body.has("importance")
        ? CustomerInput.requiredEnum(body, "importance", TaskImportance.class).level()
        : null;
  }

  private static String parseView(String view) {
    if (view == null || view.isBlank()) {
      return null;
    }
    String value = view.strip().toUpperCase(java.util.Locale.ROOT);
    if (!Set.of("PERSONAL", "ASSIGNED", "SHARED").contains(value)) {
      throw CustomerInput.invalid(
          "view", FieldErrorCode.NOT_ALLOWED, "PERSONAL, ASSIGNED, SHARED 중 하나여야 합니다.");
    }
    return value;
  }

  private static TaskListItem.OpenTask openTask(
      TaskAttribution attribution, Map<Long, String> names) {
    if (attribution == null || attribution.openedByMembershipId() == null) {
      return null;
    }
    Long claimed = attribution.claimedByMembershipId();
    if (claimed == null && attribution.shared()) {
      return null;
    }
    return new TaskListItem.OpenTask(
        claimed == null ? "WAITING" : "CLAIMED",
        attribution.openedByMembershipId(),
        names.get(attribution.openedByMembershipId()),
        claimed,
        claimed == null ? null : names.get(claimed));
  }

  private TaskListItem listItem(
      TaskListRow listRow,
      TaskAttribution attribution,
      Map<Long, String> names,
      boolean revealWho) {
    TaskRow row = listRow.task();
    boolean shared = attribution != null && attribution.shared();
    boolean assignedByOther =
        attribution != null
            && attribution.actorMembershipId() != null
            && !attribution.actorMembershipId().equals(row.assigneeMembershipId());
    Long origin =
        !revealWho
                || attribution == null
                || attribution.originMembershipId() == null
                || attribution.originMembershipId().equals(row.assigneeMembershipId())
            ? null
            : attribution.originMembershipId();
    return new TaskListItem(
        row.id(),
        row.title(),
        row.assigneeMembershipId(),
        listRow.assigneeName(),
        row.dueDate(),
        formatTime(row.dueTime()),
        row.relatedCustomerId(),
        listRow.relatedCustomerName(),
        row.relatedPropertyId(),
        listRow.relatedPropertyName(),
        row.memo(),
        row.completedAt() == null ? null : TimeRules.toDisplayOffset(row.completedAt()),
        row.status(),
        row.sourceType(),
        row.sourceId(),
        row.officeId(),
        TimeRules.toDisplayOffset(row.createdAt()),
        TimeRules.toDisplayOffset(row.updatedAt()),
        row.version(),
        shared ? "SHARED" : assignedByOther ? "ASSIGNED" : "PERSONAL",
        shared,
        shared && attribution.action() != null && "CLAIM".equals(attribution.action()),
        !revealWho || attribution == null ? null : attribution.actorMembershipId(),
        !revealWho || attribution == null || attribution.actorMembershipId() == null
            ? null
            : names.get(attribution.actorMembershipId()),
        !revealWho || attribution == null || attribution.createdAt() == null
            ? null
            : TimeRules.toDisplayOffset(attribution.createdAt()),
        origin,
        origin == null ? null : names.get(origin),
        revealWho && handoff.enabled() ? openTask(attribution, names) : null,
        taskKinds.shown(row.taskKind()),
        TaskImportance.nameOf(row.importance()));
  }

  private static String keyword(String raw) {
    if (raw == null) {
      return null;
    }
    String stripped = raw.strip();
    if (stripped.isEmpty()) {
      return null;
    }
    if (InputRules.length(stripped) > InputRules.NAME_MAX) {
      throw BusinessException.withFieldErrors(
          ErrorCode.INVALID_REQUEST,
          List.of(new FieldErrorItem("q", FieldErrorCode.TOO_LONG, "검색어가 너무 깁니다.")));
    }
    return stripped;
  }
}
