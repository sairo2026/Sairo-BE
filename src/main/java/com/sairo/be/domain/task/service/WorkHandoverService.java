package com.sairo.be.domain.task.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.task.dto.response.HandoverResponses.Delegation;
import com.sairo.be.domain.task.dto.response.HandoverResponses.Delegations;
import com.sairo.be.domain.task.dto.response.HandoverResponses.HandoverItem;
import com.sairo.be.domain.task.dto.response.HandoverResponses.HandoverItems;
import com.sairo.be.domain.task.dto.response.HandoverResponses.HandoverPreview;
import com.sairo.be.domain.task.dto.response.HandoverResponses.History;
import com.sairo.be.domain.task.dto.response.HandoverResponses.HistoryItem;
import com.sairo.be.domain.task.dto.response.HandoverResponses.KindCount;
import com.sairo.be.domain.task.dto.response.HandoverResponses.MoveResult;
import com.sairo.be.domain.task.dto.response.HandoverResponses.ReturnResult;
import com.sairo.be.domain.task.dto.response.HandoverResponses.TransferResult;
import com.sairo.be.domain.task.repository.HandoverRepository;
import com.sairo.be.domain.task.repository.HandoverRepository.DelegationRow;
import com.sairo.be.domain.task.repository.HandoverRepository.EventRow;
import com.sairo.be.domain.task.repository.HandoverRepository.ItemRow;
import com.sairo.be.domain.task.repository.HandoverRepository.Position;
import com.sairo.be.domain.task.repository.HandoverRepository.TargetKey;
import com.sairo.be.domain.task.repository.WorkRepository;
import com.sairo.be.domain.task.repository.WorkRepository.Member;
import com.sairo.be.domain.task.service.WorkInput.Ref;
import com.sairo.be.domain.task.service.WorkMover.Move;
import com.sairo.be.domain.task.service.WorkMover.Moved;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.WorkHandoffSwitch;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class WorkHandoverService {

  private static final int COUNT_CAP = 1000;
  private static final Set<String> KEYS =
      Set.of("fromMembershipId", "toMembershipId", "mode", "returnOn", "delegationId", "items");
  private static final Set<String> DATE_KEYS = Set.of("returnOn");
  private static final String RECEIVED_MESSAGE = "대표가 진행 중인 업무를 인계했습니다. 담당 목록에서 새로 받은 업무를 확인해 주세요.";
  private static final String RELEASED_MESSAGE = "맡고 있던 진행 중인 업무가 다른 구성원에게 인계됐습니다.";

  private final HandoverRepository repository;
  private final WorkRepository workRepository;
  private final WorkMover mover;
  private final OfficeMembershipLock officeLock;
  private final IdempotentRequests idempotentRequests;
  private final NotificationPublisher notificationPublisher;
  private final MemberDisplayNames displayNames;
  private final WorkHandoffSwitch handoff;
  private final Clock clock;

  public WorkHandoverService(
      HandoverRepository repository,
      WorkRepository workRepository,
      WorkMover mover,
      OfficeMembershipLock officeLock,
      IdempotentRequests idempotentRequests,
      NotificationPublisher notificationPublisher,
      MemberDisplayNames displayNames,
      WorkHandoffSwitch handoff,
      Clock clock) {
    this.repository = repository;
    this.workRepository = workRepository;
    this.mover = mover;
    this.officeLock = officeLock;
    this.idempotentRequests = idempotentRequests;
    this.notificationPublisher = notificationPublisher;
    this.displayNames = displayNames;
    this.handoff = handoff;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public HandoverPreview preview(StaffPrincipal principal, Long fromMembershipId) {
    handoff.requireEnabled();
    Member from = member(principal, fromMembershipId);
    List<KindCount> kinds = new ArrayList<>();
    for (String type : WorkInput.HANDOVER_TYPES) {
      int count = repository.count(principal.officeId(), type, from.id(), COUNT_CAP + 1);
      kinds.add(new KindCount(type, Math.min(count, COUNT_CAP), count > COUNT_CAP));
    }
    return new HandoverPreview(
        from.id(),
        displayNames.names(principal.officeId(), List.of(from.id())).get(from.id()),
        kinds);
  }

  @Transactional(readOnly = true)
  public HandoverItems items(
      StaffPrincipal principal,
      Long fromMembershipId,
      String targetType,
      String cursor,
      Integer size) {
    handoff.requireEnabled();
    int limit = PageQuery.of(null, size).size();
    String type = WorkInput.type(targetType, WorkInput.HANDOVER_TYPES);
    Position after = position(cursor);
    Member from = member(principal, fromMembershipId);
    List<ItemRow> rows = repository.items(principal.officeId(), type, from.id(), after, limit + 1);
    boolean hasNext = rows.size() > limit;
    List<ItemRow> page = hasNext ? rows.subList(0, limit) : rows;
    ItemRow last = hasNext ? page.getLast() : null;
    return new HandoverItems(
        page.stream()
            .map(row -> new HandoverItem(type, row.id(), row.title(), row.version()))
            .toList(),
        last == null ? null : last.micros() + "." + last.id(),
        hasNext);
  }

  @Transactional
  public TransferResult transfer(StaffPrincipal principal, String idempotencyKey, JsonNode body) {
    handoff.requireEnabled();
    CustomerInput.requireObject(body, KEYS);
    Long from = CustomerInput.requiredLong(body, "fromMembershipId");
    Long to = CustomerInput.requiredLong(body, "toMembershipId");
    boolean leave = leave(body);
    LocalDate returnOn = CustomerInput.optionalDate(body, "returnOn");
    Long delegationId = CustomerInput.optionalLong(body, "delegationId");
    List<Ref> items = WorkInput.items(body, true, WorkInput.HANDOVER_TYPES);
    if (from.equals(to)) {
      throw CustomerInput.invalid(
          "toMembershipId", FieldErrorCode.NOT_ALLOWED, "같은 구성원에게는 넘길 수 없습니다.");
    }
    if (!leave && (returnOn != null || delegationId != null)) {
      throw CustomerInput.invalid(
          returnOn != null ? "returnOn" : "delegationId",
          FieldErrorCode.NOT_ALLOWED,
          "휴가 위임에서만 보낼 수 있습니다.");
    }
    if (leave && returnOn == null && delegationId == null) {
      throw CustomerInput.invalid("returnOn", FieldErrorCode.REQUIRED, "돌려줄 날짜를 입력해 주세요.");
    }
    officeLock.lockExclusive(principal.officeId());
    requireOwner(principal);
    TransferResult result =
        idempotentRequests.execute(
            principal,
            "POST /api/work/handover/transfer",
            idempotencyKey,
            body,
            TransferResult.class,
            200,
            () -> doTransfer(principal, from, to, leave, returnOn, delegationId, items));
    return new TransferResult(
        result.moved(), result.failed(), result.delegationId(), titled(principal, result.items()));
  }

  private TransferResult doTransfer(
      StaffPrincipal principal,
      Long from,
      Long to,
      boolean leave,
      LocalDate returnOn,
      Long delegationId,
      List<Ref> items) {
    Member original = member(principal, from);
    if (!member(principal, to).agentOrOwner()) {
      throw CustomerInput.invalid(
          "toMembershipId", FieldErrorCode.NOT_ALLOWED, "승인된 대표 또는 중개사에게만 넘길 수 있습니다.");
    }
    Instant now = clock.instant();
    Long delegation =
        leave ? delegation(principal, original, to, returnOn, delegationId, now) : null;
    Move move = new Move(principal.officeId(), principal.membershipId(), from, to, now);
    Set<String> allowed =
        leave
            ? mover.acceptable(principal.officeId(), original)
            : Set.copyOf(WorkInput.HANDOVER_TYPES);
    List<MoveResult> results = new ArrayList<>();
    int moved = 0;
    for (Ref ref : items) {
      if (!allowed.contains(ref.type())) {
        results.add(new MoveResult(ref.type(), ref.id(), "NOT_RETURNABLE", null, null));
        continue;
      }
      Moved outcome = mover.move(move, ref.type(), ref.id(), ref.version(), null);
      results.add(outcome.result());
      if (outcome.eventId() != null) {
        moved++;
        if (delegation != null) {
          repository.addDelegationItem(delegation, ref.type(), ref.id(), outcome.eventId());
        }
      }
    }
    if (moved == 0 && delegationId == null) {
      if (delegation != null) {
        repository.deleteDelegation(delegation);
      }
      delegation = null;
    }
    if (moved > 0) {
      notify(principal, to, RECEIVED_MESSAGE);
      notify(principal, from, RELEASED_MESSAGE);
    }
    return new TransferResult(moved, items.size() - moved, delegation, results);
  }

  private Long delegation(
      StaffPrincipal principal,
      Member original,
      long to,
      LocalDate returnOn,
      Long delegationId,
      Instant now) {
    LocalDate today = TimeRules.displayDate(now);
    if (delegationId == null) {
      if (!returnOn.isAfter(today)) {
        throw CustomerInput.invalid(
            "returnOn", FieldErrorCode.OUT_OF_RANGE, "돌려줄 날짜는 내일 이후여야 합니다.");
      }
      return repository.createDelegation(
          principal.officeId(),
          original.id(),
          original.role(),
          to,
          returnOn,
          principal.membershipId(),
          now);
    }
    return repository
        .lockDelegation(principal.officeId(), delegationId)
        .filter(
            row -> "ACTIVE".equals(row.status()) && row.from() == original.id() && row.to() == to)
        .filter(row -> row.returnOn().isAfter(today))
        .filter(row -> returnOn == null || returnOn.equals(row.returnOn()))
        .map(DelegationRow::id)
        .orElseThrow(
            () ->
                CustomerInput.invalid(
                    "delegationId", FieldErrorCode.NOT_ALLOWED, "이어서 넘길 수 있는 휴가 위임이 아닙니다."));
  }

  @Transactional
  public ReturnResult returnDelegation(
      StaffPrincipal principal, Long delegationId, String idempotencyKey) {
    handoff.requireEnabled();
    officeLock.lockExclusive(principal.officeId());
    requireOwner(principal);
    ReturnResult result =
        idempotentRequests.execute(
            principal,
            "POST /api/work/handover/delegations/" + delegationId + "/return",
            idempotencyKey,
            null,
            ReturnResult.class,
            200,
            () -> doReturn(principal, delegationId));
    return new ReturnResult(
        result.moved(),
        result.failed(),
        result.remaining(),
        result.status(),
        titled(principal, result.items()));
  }

  private ReturnResult doReturn(StaffPrincipal principal, long delegationId) {
    DelegationRow row =
        repository
            .lockDelegation(principal.officeId(), delegationId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (!"ACTIVE".equals(row.status())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Member original =
        workRepository
            .member(principal.officeId(), row.from())
            .filter(Member::approved)
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    Instant now = clock.instant();
    Move move = new Move(principal.officeId(), principal.membershipId(), row.to(), row.from(), now);
    List<TargetKey> open =
        repository.openDelegationItems(
            delegationId, mover.acceptable(principal.officeId(), original), WorkInput.ITEM_LIMIT);
    if (open.isEmpty() && row.remaining() > 0) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Map<Ref, Long> eventIds =
        open.stream()
            .collect(
                Collectors.toMap(
                    item -> new Ref(item.type(), item.id(), null), TargetKey::eventId));
    List<Ref> refs = eventIds.keySet().stream().sorted(WorkInput.LOCKING).toList();
    List<MoveResult> results = new ArrayList<>();
    int moved = 0;
    for (Ref ref : refs) {
      Moved outcome = mover.move(move, ref.type(), ref.id(), null, eventIds.get(ref));
      results.add(outcome.result());
      if (outcome.eventId() != null) {
        moved++;
      }
    }
    repository.closeDelegationItems(delegationId, open, now);
    int remaining = repository.recordReturned(delegationId, row.returned() + moved, now);
    if (moved > 0) {
      notify(principal, row.from(), RECEIVED_MESSAGE);
      notify(principal, row.to(), RELEASED_MESSAGE);
    }
    return new ReturnResult(
        moved, results.size() - moved, remaining, remaining == 0 ? "RETURNED" : "ACTIVE", results);
  }

  @Transactional
  public Delegation changeReturnOn(StaffPrincipal principal, Long delegationId, JsonNode body) {
    handoff.requireEnabled();
    CustomerInput.requireObject(body, DATE_KEYS);
    LocalDate returnOn = CustomerInput.requiredDate(body, "returnOn");
    if (returnOn.isBefore(TimeRules.displayDate(clock.instant()))) {
      throw CustomerInput.invalid("returnOn", FieldErrorCode.OUT_OF_RANGE, "돌려줄 날짜는 오늘 이후여야 합니다.");
    }
    lockActive(principal, delegationId);
    repository.changeReturnOn(delegationId, returnOn);
    return current(principal, delegationId);
  }

  @Transactional
  public Delegation cancel(StaffPrincipal principal, Long delegationId) {
    handoff.requireEnabled();
    lockActive(principal, delegationId);
    repository.cancelDelegation(delegationId, clock.instant());
    return current(principal, delegationId);
  }

  private void lockActive(StaffPrincipal principal, long delegationId) {
    officeLock.lockExclusive(principal.officeId());
    requireOwner(principal);
    DelegationRow row =
        repository
            .lockDelegation(principal.officeId(), delegationId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (!"ACTIVE".equals(row.status())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  private Delegation current(StaffPrincipal principal, long delegationId) {
    DelegationRow row = repository.lockDelegation(principal.officeId(), delegationId).orElseThrow();
    return shown(
        row,
        displayNames.names(principal.officeId(), List.of(row.from(), row.to())),
        TimeRules.displayDate(clock.instant()));
  }

  private static Delegation shown(DelegationRow row, Map<Long, String> names, LocalDate today) {
    return new Delegation(
        row.id(),
        row.from(),
        names.get(row.from()),
        row.to(),
        names.get(row.to()),
        row.returnOn(),
        "ACTIVE".equals(row.status()) && !row.returnOn().isAfter(today),
        row.status(),
        row.total(),
        row.remaining(),
        row.returned(),
        row.stopReason(),
        TimeRules.toDisplayOffset(row.createdAt()),
        TimeRules.toDisplayOffset(row.closedAt()));
  }

  @Transactional(readOnly = true)
  public Delegations delegations(
      StaffPrincipal principal, String status, String cursor, Integer size) {
    handoff.requireEnabled();
    int limit = PageQuery.of(null, size).size();
    String wanted = status == null || status.isBlank() ? "ACTIVE" : status.strip();
    if (!Set.of("ACTIVE", "RETURNED", "CANCELLED").contains(wanted)) {
      throw CustomerInput.invalid(
          "status", FieldErrorCode.NOT_ALLOWED, "ACTIVE, RETURNED, CANCELLED 중 하나여야 합니다.");
    }
    List<DelegationRow> rows =
        repository.delegations(principal.officeId(), wanted, WorkInput.idCursor(cursor), limit + 1);
    boolean hasNext = rows.size() > limit;
    List<DelegationRow> page = hasNext ? rows.subList(0, limit) : rows;
    Set<Long> members = new HashSet<>();
    page.forEach(row -> members.addAll(List.of(row.from(), row.to())));
    Map<Long, String> names = displayNames.names(principal.officeId(), members);
    LocalDate today = TimeRules.displayDate(clock.instant());
    return new Delegations(
        page.stream().map(row -> shown(row, names, today)).toList(),
        hasNext ? String.valueOf(page.getLast().id()) : null,
        hasNext);
  }

  @Transactional(readOnly = true)
  public History history(
      StaffPrincipal principal, String targetType, Long targetId, String cursor, Integer size) {
    handoff.requireEnabled();
    int limit = PageQuery.of(null, size).size();
    String type = WorkInput.type(targetType, WorkInput.HANDOVER_TYPES);
    if ("TASK".equals(type)
        && !"OWNER".equals(member(principal, principal.membershipId()).role())
        && workRepository.sharedTaskDenied(
            principal.officeId(), targetId, principal.membershipId())) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    List<EventRow> rows =
        repository.history(
            principal.officeId(), type, targetId, WorkInput.idCursor(cursor), limit + 1);
    boolean hasNext = rows.size() > limit;
    List<EventRow> page = hasNext ? rows.subList(0, limit) : rows;
    Set<Long> members = new HashSet<>();
    page.forEach(
        row -> {
          members.add(row.from());
          members.add(row.to());
          members.add(row.actor());
        });
    Map<Long, String> names = displayNames.names(principal.officeId(), members);
    return new History(
        page.stream()
            .map(
                row ->
                    new HistoryItem(
                        row.id(),
                        row.action(),
                        row.from(),
                        row.from() == null ? null : names.get(row.from()),
                        row.to(),
                        names.get(row.to()),
                        row.actor(),
                        names.get(row.actor()),
                        TimeRules.toDisplayOffset(row.createdAt())))
            .toList(),
        hasNext ? String.valueOf(page.getLast().id()) : null,
        hasNext);
  }

  private List<MoveResult> titled(StaffPrincipal principal, List<MoveResult> items) {
    Map<String, Map<Long, String>> titles = new HashMap<>();
    items.stream()
        .collect(
            Collectors.groupingBy(
                MoveResult::targetType,
                Collectors.mapping(MoveResult::targetId, Collectors.toList())))
        .forEach(
            (type, ids) -> titles.put(type, repository.titles(principal.officeId(), type, ids)));
    return items.stream()
        .map(item -> item.withTitle(titles.get(item.targetType()).get(item.targetId())))
        .toList();
  }

  private Member member(StaffPrincipal principal, Long membershipId) {
    return workRepository
        .member(principal.officeId(), membershipId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private void requireOwner(StaffPrincipal principal) {
    workRepository
        .member(principal.officeId(), principal.membershipId())
        .filter(member -> member.approved() && "OWNER".equals(member.role()))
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

  private static boolean leave(JsonNode body) {
    String mode = CustomerInput.requiredText(body, "mode", 10, false);
    return switch (mode) {
      case "TRANSFER" -> false;
      case "LEAVE" -> true;
      default ->
          throw CustomerInput.invalid(
              "mode", FieldErrorCode.NOT_ALLOWED, "TRANSFER, LEAVE 중 하나여야 합니다.");
    };
  }

  private static Position position(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String[] parts = raw.split("\\.", -1);
    try {
      if (raw.length() <= 45 && parts.length == 2) {
        long micros = Long.parseLong(parts[0]);
        long id = Long.parseLong(parts[1]);
        if (id > 0 && Math.abs(micros) < 100_000_000_000_000_000L) {
          return new Position(micros, id);
        }
      }
    } catch (NumberFormatException e) {
      throw invalidCursor();
    }
    throw invalidCursor();
  }

  private static BusinessException invalidCursor() {
    return CustomerInput.invalid("cursor", FieldErrorCode.INVALID_FORMAT, "이동 위치가 올바르지 않습니다.");
  }
}
