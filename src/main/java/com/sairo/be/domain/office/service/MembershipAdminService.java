package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.dto.response.MembershipLegalIdentityResponse;
import com.sairo.be.domain.office.dto.response.MembershipResultResponse;
import com.sairo.be.domain.office.dto.response.MembershipRoleUpdateResponse;
import com.sairo.be.domain.office.entity.MemberLegalIdentity;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.mapper.MembershipMapper;
import com.sairo.be.domain.office.repository.MembershipRecordRepository;
import com.sairo.be.domain.office.repository.MembershipRecordRepository.Row;
import com.sairo.be.domain.office.repository.OfficeMembershipHistoryRepository;
import com.sairo.be.domain.office.repository.OfficeMembershipHistoryRepository.Actor;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.MemberWorkHandover.WorkKind;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class MembershipAdminService {

  private final MembershipRecordRepository repository;
  private final OfficeMembershipHistoryRepository historyRepository;
  private final MemberSessionRefreshService sessionRefreshService;
  private final StepUpState stepUpState;
  private final AdvisoryLock advisoryLock;
  private final MemberWorkHandoverService workHandoverService;
  private final DeputyQuotaService quotaService;
  private final NotificationPublisher notificationPublisher;
  private final JdbcClient jdbcClient;
  private final Clock clock;

  public MembershipAdminService(
      MembershipRecordRepository repository,
      OfficeMembershipHistoryRepository historyRepository,
      MemberSessionRefreshService sessionRefreshService,
      StepUpState stepUpState,
      AdvisoryLock advisoryLock,
      MemberWorkHandoverService workHandoverService,
      DeputyQuotaService quotaService,
      NotificationPublisher notificationPublisher,
      JdbcClient jdbcClient,
      Clock clock) {
    this.repository = repository;
    this.historyRepository = historyRepository;
    this.sessionRefreshService = sessionRefreshService;
    this.stepUpState = stepUpState;
    this.advisoryLock = advisoryLock;
    this.workHandoverService = workHandoverService;
    this.quotaService = quotaService;
    this.notificationPublisher = notificationPublisher;
    this.jdbcClient = jdbcClient;
    this.clock = clock;
  }

  @Transactional
  public MembershipRoleUpdateResponse changeRole(
      StaffPrincipal owner,
      HttpSession session,
      Long membershipId,
      long expectedVersion,
      OfficeMembershipRole role,
      String qualificationNumber,
      Boolean ownerConfirmed) {
    if (role == OfficeMembershipRole.OWNER) {
      throw MembershipRules.invalid("role", FieldErrorCode.NOT_ALLOWED, "대표 변경은 대표 이전 절차를 써야 합니다.");
    }
    stepUpState.require(session);
    if (role == OfficeMembershipRole.DEPUTY) {
      advisoryLock.lockForTransaction("membership-quota:" + owner.officeId());
    }
    Row row = lockInOffice(owner, membershipId);
    if (row.version() != expectedVersion) {
      throw BusinessException.versionConflict(row.version());
    }
    if (row.role() == OfficeMembershipRole.OWNER) {
      throw MembershipRules.invalid("role", FieldErrorCode.NOT_ALLOWED, "대표의 역할은 바꿀 수 없습니다.");
    }
    if (row.status() != OfficeMembershipStatus.APPROVED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (role == OfficeMembershipRole.DEPUTY
        && row.role() != OfficeMembershipRole.DEPUTY
        && quotaService.wouldExceedWithAdditionalDeputy(owner.officeId())) {
      throw new BusinessException(ErrorCode.DEPUTY_QUOTA_EXCEEDED);
    }
    Instant now = clock.instant();
    boolean promotion =
        role == OfficeMembershipRole.AGENT && row.role() == OfficeMembershipRole.DEPUTY;
    if (promotion) {
      String number = MembershipRules.requirePromotionNumber(qualificationNumber, ownerConfirmed);
      repository.promoteToAgent(membershipId, number, now);
      historyRepository.insert(
          membershipId,
          OfficeMembershipStatus.APPROVED,
          OfficeMembershipStatus.APPROVED,
          Actor.OWNER,
          owner.membershipId(),
          "ROLE_PROMOTED_TO_AGENT: 대표가 자격을 직접 확인하고 자격증 번호를 입력",
          now);
    } else {
      repository.changeRole(membershipId, role, now);
    }
    if (role == OfficeMembershipRole.DEPUTY) {
      workHandoverService.handOverToOwner(owner.officeId(), membershipId, now);
    }
    publishToMember(
        owner.officeId(), membershipId, MembershipNotices.roleChanged(officeName(owner), role));
    stepUpState.consume(session);
    sessionRefreshService.refreshAfterCommit(row.userId());
    return MembershipMapper.toRoleResult(repository.find(membershipId).orElseThrow());
  }

  @Transactional
  public MembershipLegalIdentityResponse recordLegalIdentity(
      StaffPrincipal owner,
      Long officeId,
      Long membershipId,
      long expectedVersion,
      MemberLegalIdentity legalIdentity,
      Boolean ownerConfirmed) {
    if (!officeId.equals(owner.officeId())) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    LegalIdentityRules.requireOwnerConfirmed(ownerConfirmed);
    Row row = lockInOffice(owner, membershipId);
    if (row.version() != expectedVersion) {
      throw BusinessException.versionConflict(row.version());
    }
    if (row.status() != OfficeMembershipStatus.APPROVED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    LegalIdentityRules.requireRecordable(legalIdentity, row.role());
    Instant now = clock.instant();
    repository.recordLegalIdentity(membershipId, legalIdentity, owner.membershipId(), now);
    historyRepository.insert(
        membershipId,
        OfficeMembershipStatus.APPROVED,
        OfficeMembershipStatus.APPROVED,
        Actor.OWNER,
        owner.membershipId(),
        "LEGAL_IDENTITY_RECORDED: " + legalIdentity.name(),
        now);
    Row saved = repository.find(membershipId).orElseThrow();
    return MembershipMapper.toLegalIdentityResult(
        saved,
        LegalIdentityRules.needsConfirmation(
            saved.status().name(), saved.role().name(), saved.legalIdentity()));
  }

  public record WorkHandoverResult(
      Long fromMembershipId,
      Long toMembershipId,
      Map<String, Integer> handedOver,
      long contractsNotHandedOver,
      long visitsNotHandedOver) {}

  @Transactional
  public WorkHandoverResult handOverWork(
      StaffPrincipal owner, Long fromMembershipId, Long toMembershipId, List<String> kindNames) {
    if (toMembershipId == null) {
      throw MembershipRules.invalid("toMembershipId", FieldErrorCode.REQUIRED, "받을 구성원이 필요합니다.");
    }
    if (fromMembershipId.equals(toMembershipId)) {
      throw MembershipRules.invalid(
          "toMembershipId", FieldErrorCode.NOT_ALLOWED, "같은 구성원에게는 넘길 수 없습니다.");
    }
    Set<WorkKind> kinds = parseKinds(kindNames);
    advisoryLock.lockForTransaction("owner-transfer:" + owner.officeId());
    advisoryLock.lockForTransaction("work-handover:" + owner.officeId());
    Row caller = repository.find(owner.membershipId()).orElse(null);
    if (caller == null
        || caller.officeId() != owner.officeId()
        || caller.status() != OfficeMembershipStatus.APPROVED
        || caller.role() != OfficeMembershipRole.OWNER) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    Row first = lockSharedInOffice(owner, Math.min(fromMembershipId, toMembershipId));
    Row second = lockSharedInOffice(owner, Math.max(fromMembershipId, toMembershipId));
    Row from = first.id() == fromMembershipId ? first : second;
    Row to = first.id() == toMembershipId ? first : second;
    if (from.status() != OfficeMembershipStatus.APPROVED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (to.status() != OfficeMembershipStatus.APPROVED
        || to.role() == OfficeMembershipRole.DEPUTY) {
      throw MembershipRules.invalid(
          "toMembershipId", FieldErrorCode.NOT_ALLOWED, "승인된 대표 또는 중개사에게만 넘길 수 있습니다.");
    }
    Instant now = clock.instant();
    Map<WorkKind, Integer> changed =
        workHandoverService.handOver(owner.officeId(), from.id(), to.id(), kinds, now);
    Map<String, Integer> summary = new LinkedHashMap<>();
    changed.forEach((kind, count) -> summary.put(kind.name(), count));
    int total = changed.values().stream().mapToInt(Integer::intValue).sum();
    long historyMembershipId = from.id() == owner.membershipId() ? to.id() : from.id();
    historyRepository.insert(
        historyMembershipId,
        OfficeMembershipStatus.APPROVED,
        OfficeMembershipStatus.APPROVED,
        Actor.OWNER,
        owner.membershipId(),
        "WORK_HANDOVER: 보내는 구성원 "
            + from.id()
            + ", 받는 구성원 "
            + to.id()
            + ", 종류 "
            + kinds.stream().map(Enum::name).sorted().toList()
            + ", 건수 "
            + summary,
        now);
    if (total > 0) {
      publishToMember(
          owner.officeId(), to.id(), "대표가 진행 중인 업무를 인계했습니다. 담당 목록에서 새로 받은 고객, 매물, 업무를 확인해 주세요.");
    }
    return new WorkHandoverResult(
        from.id(),
        to.id(),
        summary,
        workHandoverService.countOpenContracts(owner.officeId(), from.id()),
        workHandoverService.countOpen(WorkKind.VISIT, owner.officeId(), from.id()));
  }

  private static final Set<WorkKind> HANDOVER_KINDS =
      EnumSet.of(WorkKind.CUSTOMER, WorkKind.PROPERTY, WorkKind.TASK);

  private static Set<WorkKind> parseKinds(List<String> names) {
    if (names == null || names.isEmpty()) {
      return EnumSet.copyOf(HANDOVER_KINDS);
    }
    Set<WorkKind> kinds = EnumSet.noneOf(WorkKind.class);
    for (String name : names) {
      WorkKind kind;
      try {
        kind = WorkKind.valueOf(name == null ? "" : name.strip().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException e) {
        kind = null;
      }
      if (kind == null || !HANDOVER_KINDS.contains(kind)) {
        throw MembershipRules.invalid(
            "kinds", FieldErrorCode.NOT_ALLOWED, "CUSTOMER, PROPERTY, TASK 중에서 골라 주세요.");
      }
      kinds.add(kind);
    }
    return kinds;
  }

  @Transactional
  public MembershipResultResponse suspend(StaffPrincipal owner, Long membershipId, String reason) {
    Row row = lockInOffice(owner, membershipId);
    requireNotLastOwner(row);
    if (row.status() != OfficeMembershipStatus.APPROVED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant now = clock.instant();
    repository.suspend(membershipId, reason.strip(), now);
    workHandoverService.handOverToOwner(owner.officeId(), membershipId, now);
    historyRepository.insert(
        membershipId,
        OfficeMembershipStatus.APPROVED,
        OfficeMembershipStatus.SUSPENDED,
        Actor.OWNER,
        owner.membershipId(),
        reason.strip(),
        now);
    publishToMember(owner.officeId(), membershipId, MembershipNotices.suspended(officeName(owner)));
    sessionRefreshService.terminateAfterCommit(List.of(row.userId()));
    return MembershipMapper.toResult(repository.find(membershipId).orElseThrow());
  }

  @Transactional
  public MembershipResultResponse reinstate(StaffPrincipal owner, Long membershipId) {
    Row row = lockInOffice(owner, membershipId);
    if (row.status() != OfficeMembershipStatus.SUSPENDED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant now = clock.instant();
    try {
      repository.reinstate(membershipId, now);
    } catch (DataIntegrityViolationException e) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    historyRepository.insert(
        membershipId,
        OfficeMembershipStatus.SUSPENDED,
        OfficeMembershipStatus.APPROVED,
        Actor.OWNER,
        owner.membershipId(),
        null,
        now);
    publishToMember(
        owner.officeId(), membershipId, MembershipNotices.reinstated(officeName(owner)));
    return MembershipMapper.toResult(repository.find(membershipId).orElseThrow());
  }

  @Transactional
  public void revoke(StaffPrincipal owner, HttpSession session, Long membershipId, String reason) {
    stepUpState.require(session);
    Row row = lockInOffice(owner, membershipId);
    requireNotLastOwner(row);
    if (row.status() != OfficeMembershipStatus.APPROVED
        && row.status() != OfficeMembershipStatus.SUSPENDED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant now = clock.instant();
    repository.revoke(membershipId, "OWNER", reason.strip(), now);
    workHandoverService.handOverToOwner(owner.officeId(), membershipId, now);
    historyRepository.insert(
        membershipId,
        row.status(),
        OfficeMembershipStatus.REVOKED,
        Actor.OWNER,
        owner.membershipId(),
        reason.strip(),
        now);
    stepUpState.consume(session);
    sessionRefreshService.terminateAfterCommit(List.of(row.userId()));
  }

  @Transactional
  public void leave(StaffPrincipal principal) {
    advisoryLock.lockForTransaction("office-owner:" + principal.officeId());
    Row row =
        repository
            .lock(principal.membershipId())
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (row.status() != OfficeMembershipStatus.APPROVED) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    requireNotLastOwner(row);
    Instant now = clock.instant();
    repository.revoke(row.id(), "SELF", null, now);
    workHandoverService.handOverToOwner(principal.officeId(), row.id(), now);
    historyRepository.insert(
        row.id(),
        OfficeMembershipStatus.APPROVED,
        OfficeMembershipStatus.REVOKED,
        Actor.APPLICANT,
        null,
        null,
        now);
    sessionRefreshService.refreshAfterCommit(row.userId());
  }

  private void publishToMember(Long officeId, Long membershipId, String message) {
    notificationPublisher.publishToMembership(
        membershipId, new Notice(officeId, null, "SECURITY_ALERT", message, "NONE", null));
  }

  private String officeName(StaffPrincipal owner) {
    return jdbcClient
        .sql("SELECT name FROM office WHERE id = :id")
        .param("id", owner.officeId())
        .query(String.class)
        .single();
  }

  private void requireNotLastOwner(Row row) {
    if (row.role() == OfficeMembershipRole.OWNER) {
      throw new BusinessException(ErrorCode.LAST_OWNER);
    }
  }

  private Row lockSharedInOffice(StaffPrincipal owner, Long membershipId) {
    return repository
        .lockShared(membershipId)
        .filter(found -> found.officeId() == owner.officeId())
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private Row lockInOffice(StaffPrincipal owner, Long membershipId) {
    return repository
        .lock(membershipId)
        .filter(found -> found.officeId() == owner.officeId())
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }
}
