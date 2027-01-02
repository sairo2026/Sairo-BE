package com.sairo.be.domain.task.service;

import com.sairo.be.domain.task.repository.HandoverRepository;
import com.sairo.be.domain.task.repository.HandoverRepository.DelegationRow;
import com.sairo.be.domain.task.repository.HandoverRepository.TargetKey;
import com.sairo.be.domain.task.repository.WorkRepository;
import com.sairo.be.domain.task.repository.WorkRepository.Member;
import com.sairo.be.domain.task.service.WorkInput.Ref;
import com.sairo.be.domain.task.service.WorkMover.Move;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.support.OfficeMembershipLock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class WorkDelegationReturns {

  static final int BATCH = 50;
  static final int MAX_ATTEMPTS = 5;
  static final Duration RETRY = Duration.ofMinutes(10);
  static final Duration BLOCKED_OFFICE_WAIT = Duration.ofHours(1);
  static final String MEMBER_UNAVAILABLE = "MEMBER_UNAVAILABLE";
  static final String VISITS_LEFT = "VISITS_LEFT";
  static final String FAILED = "FAILED";

  private static final String VISIT = "VISIT";
  private static final List<String> ROLES = List.of("DEPUTY", "AGENT", "OWNER");
  private static final String RETURNED_MESSAGE = "위임했던 업무가 돌아왔습니다. 담당 목록을 확인해 주세요.";
  private static final String RELEASED_MESSAGE = "위임받은 기간이 끝나 맡았던 업무를 원래 담당자에게 돌려줬습니다.";

  private final HandoverRepository repository;
  private final WorkRepository workRepository;
  private final WorkMover mover;
  private final OfficeMembershipLock officeLock;
  private final OfficeWriteRestriction writeRestriction;
  private final NotificationPublisher notificationPublisher;
  private final Clock clock;

  public WorkDelegationReturns(
      HandoverRepository repository,
      WorkRepository workRepository,
      WorkMover mover,
      OfficeMembershipLock officeLock,
      OfficeWriteRestriction writeRestriction,
      NotificationPublisher notificationPublisher,
      Clock clock) {
    this.repository = repository;
    this.workRepository = workRepository;
    this.mover = mover;
    this.officeLock = officeLock;
    this.writeRestriction = writeRestriction;
    this.notificationPublisher = notificationPublisher;
    this.clock = clock;
  }

  @Transactional
  public boolean returnNext(long officeId, long delegationId) {
    officeLock.lockExclusive(officeId);
    Instant now = clock.instant();
    DelegationRow row = due(officeId, delegationId, now);
    if (row == null) {
      return false;
    }
    if (writeRestriction.businessDataWriteBlocked(officeId)) {
      repository.postponeReturn(delegationId, now.plus(BLOCKED_OFFICE_WAIT), row.returnAttempts());
      return false;
    }
    Set<String> kinds = new HashSet<>(repository.openDelegationKinds(delegationId));
    kinds.remove(VISIT);
    Member original = workRepository.member(officeId, row.from()).orElse(null);
    if (!canTakeBack(officeId, row, original, kinds)) {
      stop(row, MEMBER_UNAVAILABLE, now);
      return false;
    }
    if (kinds.isEmpty()) {
      stop(row, VISITS_LEFT, now);
      return false;
    }
    return returnBatch(row, kinds, now);
  }

  @Transactional
  public void recordFailure(long officeId, long delegationId) {
    officeLock.lockExclusive(officeId);
    Instant now = clock.instant();
    DelegationRow row = due(officeId, delegationId, now);
    if (row == null) {
      return;
    }
    int attempts = row.returnAttempts() + 1;
    if (attempts < MAX_ATTEMPTS) {
      repository.postponeReturn(delegationId, now.plus(RETRY), attempts);
      return;
    }
    stop(row, FAILED, now);
  }

  private DelegationRow due(long officeId, long delegationId, Instant now) {
    return repository
        .lockDelegation(officeId, delegationId)
        .filter(row -> row.nextReturnAt() != null && !row.nextReturnAt().isAfter(now))
        .orElse(null);
  }

  private boolean canTakeBack(
      long officeId, DelegationRow row, Member original, Set<String> kinds) {
    return original != null
        && original.approved()
        && ROLES.indexOf(original.role()) >= ROLES.indexOf(row.fromRole())
        && mover.acceptable(officeId, original).containsAll(kinds);
  }

  private boolean returnBatch(DelegationRow row, Set<String> kinds, Instant now) {
    List<TargetKey> open = repository.openDelegationItems(row.id(), kinds, BATCH);
    Map<Ref, Long> eventIds =
        open.stream()
            .collect(
                Collectors.toMap(
                    item -> new Ref(item.type(), item.id(), null), TargetKey::eventId));
    Move move = new Move(row.officeId(), row.createdBy(), row.to(), row.from(), now);
    int moved = 0;
    for (Ref ref : eventIds.keySet().stream().sorted(WorkInput.LOCKING).toList()) {
      if (mover.move(move, ref.type(), ref.id(), null, eventIds.get(ref)).eventId() != null) {
        moved++;
      }
    }
    repository.closeDelegationItems(row.id(), open, now);
    int returned = row.returned() + moved;
    int remaining = repository.recordReturned(row.id(), returned, now);
    Set<String> left = new HashSet<>(repository.openDelegationKinds(row.id()));
    left.remove(VISIT);
    if (left.isEmpty() && returned > 0) {
      notify(row.officeId(), row.from(), RETURNED_MESSAGE);
      notify(row.officeId(), row.to(), RELEASED_MESSAGE);
    }
    return remaining > 0;
  }

  private void stop(DelegationRow row, String reason, Instant now) {
    repository.closeMovedItems(row, now);
    int remaining = repository.recordReturned(row.id(), row.returned(), now);
    if (remaining == 0) {
      return;
    }
    repository.stopReturn(row.id(), reason);
    notificationPublisher.publishToOwners(
        row.officeId(),
        new Notice(
            row.officeId(),
            null,
            "ASSIGNEE_CHANGED",
            ownerMessage(reason, remaining),
            "NONE",
            null));
  }

  static String ownerMessage(String reason, int remaining) {
    return switch (reason) {
      case VISITS_LEFT ->
          "휴가 위임 기간이 끝났습니다. 방문 " + remaining + "건은 고객 일정이 바뀔 수 있어 그대로 두었습니다. 업무 인계에서 확인하고 돌려주세요.";
      case MEMBER_UNAVAILABLE ->
          "휴가 위임 기간이 끝났지만 돌려받을 구성원의 소속이나 권한이 바뀌어 " + remaining + "건을 돌려주지 않았습니다. 업무 인계에서 확인해 주세요.";
      default -> "휴가 위임 기간이 끝났지만 " + remaining + "건을 돌려주지 못했습니다. 업무 인계에서 다시 돌려주세요.";
    };
  }

  private void notify(long officeId, long membershipId, String message) {
    notificationPublisher.publishToMembership(
        membershipId, new Notice(officeId, null, "ASSIGNEE_CHANGED", message, "NONE", null));
  }
}
