package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.dto.response.CoOwnerResponses.CoOwnerItem;
import com.sairo.be.domain.office.dto.response.CoOwnerResponses.CoOwnerList;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.repository.MembershipRecordRepository;
import com.sairo.be.domain.office.repository.OfficeCoOwnerRepository;
import com.sairo.be.domain.office.repository.OfficeCoOwnerRepository.Row;
import com.sairo.be.domain.office.repository.OfficeMembershipHistoryRepository;
import com.sairo.be.domain.office.repository.OfficeMembershipHistoryRepository.Actor;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.CoOwnerAuthority.Permission;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.IfMatchVersion;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.TimeRules;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class CoOwnerService {

  static final int MAX_CO_OWNERS = 10;

  private final CoOwnerAccess access;
  private final OfficeCoOwnerRepository repository;
  private final MembershipRecordRepository membershipRepository;
  private final OfficeMembershipHistoryRepository historyRepository;
  private final OfficeMembershipLock officeLock;
  private final StepUpState stepUpState;
  private final NotificationPublisher notificationPublisher;
  private final Clock clock;

  public CoOwnerService(
      CoOwnerAccess access,
      OfficeCoOwnerRepository repository,
      MembershipRecordRepository membershipRepository,
      OfficeMembershipHistoryRepository historyRepository,
      OfficeMembershipLock officeLock,
      StepUpState stepUpState,
      NotificationPublisher notificationPublisher,
      Clock clock) {
    this.access = access;
    this.repository = repository;
    this.membershipRepository = membershipRepository;
    this.historyRepository = historyRepository;
    this.officeLock = officeLock;
    this.stepUpState = stepUpState;
    this.notificationPublisher = notificationPublisher;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public CoOwnerList list(StaffPrincipal principal) {
    if (!access.enabled()) {
      return new CoOwnerList(false, false, List.of(), List.of());
    }
    List<Permission> mine =
        repository
            .find(principal.officeId(), principal.membershipId())
            .filter(row -> !row.suspended())
            .map(CoOwnerService::permissions)
            .orElse(List.of());
    return new CoOwnerList(
        true,
        principal.role() == StaffRole.OWNER,
        mine,
        repository.list(principal.officeId(), MAX_CO_OWNERS).stream()
            .map(CoOwnerService::item)
            .toList());
  }

  @Transactional
  public CoOwnerItem grant(
      StaffPrincipal owner,
      HttpSession session,
      Long membershipId,
      String ifMatch,
      Set<Permission> permissions) {
    requireEnabled();
    stepUpState.require(session);
    officeLock.lockExclusive(owner.officeId());
    requirePrimaryOwner(owner);
    var target =
        membershipRepository
            .lock(membershipId)
            .filter(found -> found.officeId() == owner.officeId())
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (target.status() != OfficeMembershipStatus.APPROVED
        || target.role() != OfficeMembershipRole.AGENT) {
      throw MembershipRules.invalid(
          "membershipId", FieldErrorCode.NOT_ALLOWED, "승인된 중개사 직원만 공동 대표로 지정할 수 있습니다.");
    }
    boolean staff = permissions.contains(Permission.STAFF);
    boolean consent = permissions.contains(Permission.CONSENT);
    Instant now = clock.instant();
    Optional<Row> existing = repository.find(owner.officeId(), membershipId);
    if (existing.isPresent()) {
      requireVersion(existing.get().version(), IfMatchVersion.parse(ifMatch));
      if (existing.get().staff() == staff && existing.get().consent() == consent) {
        return item(existing.get());
      }
      repository.changePermissions(membershipId, staff, consent, now);
    } else {
      if (ifMatch != null) {
        IfMatchVersion.parse(ifMatch);
        throw new BusinessException(ErrorCode.VERSION_CONFLICT);
      }
      if (repository.list(owner.officeId(), MAX_CO_OWNERS).size() >= MAX_CO_OWNERS) {
        throw MembershipRules.invalid(
            "membershipId",
            FieldErrorCode.OUT_OF_RANGE,
            "공동 대표는 " + MAX_CO_OWNERS + "명까지 지정할 수 있습니다.");
      }
      repository.end(membershipId, now);
      repository.insert(owner.officeId(), membershipId, staff, consent, owner.membershipId(), now);
    }
    record(owner, membershipId, "CO_OWNER_GRANTED: " + codes(permissions), now);
    notify(owner, membershipId, "공동 대표 권한이 지정됐습니다. 맡은 일: " + labels(permissions) + ".");
    stepUpState.consume(session);
    return current(owner, membershipId);
  }

  @Transactional
  public CoOwnerItem suspend(StaffPrincipal owner, Long membershipId) {
    requireEnabled();
    officeLock.lockExclusive(owner.officeId());
    requirePrimaryOwner(owner);
    if (!current(owner, membershipId).status().equals("SUSPENDED")) {
      Instant now = clock.instant();
      repository.suspend(membershipId, now);
      record(owner, membershipId, "CO_OWNER_SUSPENDED", now);
      notify(owner, membershipId, "공동 대표 권한이 정지됐습니다.");
    }
    return current(owner, membershipId);
  }

  @Transactional
  public CoOwnerItem resume(
      StaffPrincipal owner, HttpSession session, Long membershipId, String ifMatch) {
    requireEnabled();
    stepUpState.require(session);
    officeLock.lockExclusive(owner.officeId());
    requirePrimaryOwner(owner);
    CoOwnerItem before = current(owner, membershipId);
    requireVersion(before.version(), IfMatchVersion.parse(ifMatch));
    if (before.status().equals("SUSPENDED")) {
      Instant now = clock.instant();
      repository.resume(membershipId, now);
      record(owner, membershipId, "CO_OWNER_RESUMED", now);
      notify(owner, membershipId, "공동 대표 권한을 다시 쓸 수 있습니다.");
      stepUpState.consume(session);
    }
    return current(owner, membershipId);
  }

  @Transactional
  public void end(StaffPrincipal owner, Long membershipId) {
    requireEnabled();
    officeLock.lockExclusive(owner.officeId());
    requirePrimaryOwner(owner);
    membershipRepository
        .find(membershipId)
        .filter(found -> found.officeId() == owner.officeId())
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    Instant now = clock.instant();
    if (repository.end(membershipId, now) > 0) {
      record(owner, membershipId, "CO_OWNER_ENDED", now);
      notify(owner, membershipId, "공동 대표 권한이 해제됐습니다.");
    }
  }

  private void requireEnabled() {
    if (!access.enabled()) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  private void requirePrimaryOwner(StaffPrincipal owner) {
    membershipRepository
        .find(owner.membershipId())
        .filter(row -> row.officeId() == owner.officeId())
        .filter(row -> row.status() == OfficeMembershipStatus.APPROVED)
        .filter(row -> row.role() == OfficeMembershipRole.OWNER)
        .orElseThrow(() -> new BusinessException(ErrorCode.FORBIDDEN));
  }

  private CoOwnerItem current(StaffPrincipal owner, Long membershipId) {
    return repository
        .find(owner.officeId(), membershipId)
        .map(CoOwnerService::item)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private void record(StaffPrincipal owner, Long membershipId, String reason, Instant now) {
    historyRepository.insert(
        membershipId,
        OfficeMembershipStatus.APPROVED,
        OfficeMembershipStatus.APPROVED,
        Actor.OWNER,
        owner.membershipId(),
        reason,
        now);
  }

  private void notify(StaffPrincipal owner, Long membershipId, String message) {
    notificationPublisher.publishToMembership(
        membershipId, new Notice(owner.officeId(), null, "SECURITY_ALERT", message, "NONE", null));
  }

  private static void requireVersion(long version, long expectedVersion) {
    if (version != expectedVersion) {
      throw BusinessException.versionConflict(version);
    }
  }

  private static CoOwnerItem item(Row row) {
    return new CoOwnerItem(
        row.membershipId(),
        row.name(),
        row.suspended() ? "SUSPENDED" : "ACTIVE",
        permissions(row),
        TimeRules.toDisplayOffset(row.grantedAt()),
        TimeRules.toDisplayOffset(row.suspendedAt()),
        row.version());
  }

  private static List<Permission> permissions(Row row) {
    return Arrays.stream(Permission.values())
        .filter(permission -> CoOwnerAccess.has(row, permission))
        .toList();
  }

  private static String codes(Set<Permission> permissions) {
    return permissions.stream().sorted().map(Permission::name).collect(Collectors.joining(","));
  }

  private static String labels(Set<Permission> permissions) {
    return permissions.stream()
        .sorted()
        .map(permission -> permission == Permission.STAFF ? "구성원 관리" : "재위탁 동의 관리")
        .collect(Collectors.joining(", "));
  }
}
