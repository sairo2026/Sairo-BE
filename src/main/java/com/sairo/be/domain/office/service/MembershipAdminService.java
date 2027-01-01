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
import com.sairo.be.global.port.MemberDevicePurge;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.AfterCommit;
import com.sairo.be.global.support.OfficeMembershipLock;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Profile("!migrate")
@Service
public class MembershipAdminService {

  private final MembershipRecordRepository repository;
  private final OfficeMembershipHistoryRepository historyRepository;
  private final MemberSessionRefreshService sessionRefreshService;
  private final StepUpState stepUpState;
  private final AdvisoryLock advisoryLock;
  private final OfficeMembershipLock officeLock;
  private final MemberWorkHandoverService workHandoverService;
  private final DeputyQuotaService quotaService;
  private final NotificationPublisher notificationPublisher;
  private final MemberDevicePurge devicePurge;
  private final InvitationPrivacy invitationPrivacy;
  private final JdbcClient jdbcClient;
  private final Clock clock;
  private final CoOwnerAccess coOwners;

  public MembershipAdminService(
      MembershipRecordRepository repository,
      OfficeMembershipHistoryRepository historyRepository,
      MemberSessionRefreshService sessionRefreshService,
      StepUpState stepUpState,
      AdvisoryLock advisoryLock,
      OfficeMembershipLock officeLock,
      MemberWorkHandoverService workHandoverService,
      DeputyQuotaService quotaService,
      NotificationPublisher notificationPublisher,
      MemberDevicePurge devicePurge,
      InvitationPrivacy invitationPrivacy,
      JdbcClient jdbcClient,
      Clock clock,
      CoOwnerAccess coOwners) {
    this.repository = repository;
    this.historyRepository = historyRepository;
    this.sessionRefreshService = sessionRefreshService;
    this.stepUpState = stepUpState;
    this.advisoryLock = advisoryLock;
    this.officeLock = officeLock;
    this.workHandoverService = workHandoverService;
    this.quotaService = quotaService;
    this.notificationPublisher = notificationPublisher;
    this.devicePurge = devicePurge;
    this.invitationPrivacy = invitationPrivacy;
    this.jdbcClient = jdbcClient;
    this.clock = clock;
    this.coOwners = coOwners;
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
    lockForManager(owner);
    if (role == OfficeMembershipRole.DEPUTY) {
      advisoryLock.lockForTransaction("membership-quota:" + owner.officeId());
    }
    Row row = lockInOffice(owner, membershipId);
    requireVersion(row, expectedVersion);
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
      if (row.role() != role) {
        historyRepository.insert(
            membershipId,
            OfficeMembershipStatus.APPROVED,
            OfficeMembershipStatus.APPROVED,
            Actor.OWNER,
            owner.membershipId(),
            "ROLE_CHANGED_TO_" + role.name(),
            now);
      }
    }
    if (role == OfficeMembershipRole.DEPUTY) {
      coOwners.end(membershipId, now);
      workHandoverService.handOverToOwner(
          owner.officeId(), membershipId, owner.membershipId(), now);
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
    lockForManager(owner);
    Row row = lockInOffice(owner, membershipId);
    requireVersion(row, expectedVersion);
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

  @Transactional
  public MembershipResultResponse suspend(
      StaffPrincipal owner, Long membershipId, String reason, Long expectedVersion) {
    lockForManager(owner);
    Row row = lockInOffice(owner, membershipId);
    requireVersion(row, expectedVersion);
    requireNotLastOwner(row);
    if (row.status() != OfficeMembershipStatus.APPROVED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant now = clock.instant();
    repository.suspend(membershipId, reason.strip(), now);
    coOwners.end(membershipId, now);
    workHandoverService.handOverToOwner(owner.officeId(), membershipId, owner.membershipId(), now);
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
  public MembershipResultResponse reinstate(
      StaffPrincipal owner, Long membershipId, Long expectedVersion) {
    lockForManager(owner);
    Row row = lockInOffice(owner, membershipId);
    requireVersion(row, expectedVersion);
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
  public void revoke(
      StaffPrincipal owner,
      HttpSession session,
      Long membershipId,
      String reason,
      Long expectedVersion) {
    stepUpState.require(session);
    lockForManager(owner);
    Row row = lockInOffice(owner, membershipId);
    requireVersion(row, expectedVersion);
    requireNotLastOwner(row);
    if (row.status() != OfficeMembershipStatus.APPROVED
        && row.status() != OfficeMembershipStatus.SUSPENDED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant now = clock.instant();
    repository.revoke(membershipId, "OWNER", reason.strip(), now);
    coOwners.end(membershipId, now);
    workHandoverService.handOverToOwner(owner.officeId(), membershipId, owner.membershipId(), now);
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
    officeLock.lockExclusive(principal.officeId());
    advisoryLock.lockForTransaction("office-owner:" + principal.officeId());
    Row row =
        repository
            .lock(principal.membershipId())
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (row.officeId() != principal.officeId()
        || row.userId() != principal.userId()
        || row.status() != OfficeMembershipStatus.APPROVED) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    requireNotLastOwner(row);
    Instant now = clock.instant();
    repository.revoke(row.id(), "SELF", null, now);
    coOwners.end(row.id(), now);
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
    Long leftOfficeId = principal.officeId();
    AfterCommit.run(
        () -> {
          try {
            devicePurge.purgeForOffice(row.userId(), leftOfficeId);
          } catch (RuntimeException e) {
            log.error(
                "모바일 기기 등록 삭제에 실패했습니다. userId={}, officeId={}", row.userId(), leftOfficeId, e);
          }
        });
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

  private void lockForManager(StaffPrincipal owner) {
    officeLock.lockExclusive(owner.officeId());
    coOwners.requireStaffManager(owner, repository.find(owner.membershipId()).orElse(null));
  }

  private static void requireVersion(Row row, Long expectedVersion) {
    if (expectedVersion != null && row.version() != expectedVersion) {
      throw BusinessException.versionConflict(row.version());
    }
  }

  private Row lockInOffice(StaffPrincipal owner, Long membershipId) {
    Row row =
        repository
            .lock(membershipId)
            .filter(found -> found.officeId() == owner.officeId())
            .filter(invitationPrivacy::visible)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    coOwners.requireManageable(owner, membershipId);
    return row;
  }
}
