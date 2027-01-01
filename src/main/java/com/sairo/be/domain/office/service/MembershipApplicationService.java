package com.sairo.be.domain.office.service;

import com.sairo.be.domain.legal.entity.LegalNoticeRoute;
import com.sairo.be.domain.legal.service.LegalNoticeCatalog.LegalNotice;
import com.sairo.be.domain.legal.service.LegalNoticeService;
import com.sairo.be.domain.office.dto.request.MembershipCreateRequest;
import com.sairo.be.domain.office.dto.response.MembershipInvitationAcceptResponse;
import com.sairo.be.domain.office.dto.response.MembershipResultResponse;
import com.sairo.be.domain.office.dto.response.MembershipStatusResponse;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.entity.OfficeRequestSource;
import com.sairo.be.domain.office.mapper.MembershipMapper;
import com.sairo.be.domain.office.repository.MembershipRecordRepository;
import com.sairo.be.domain.office.repository.MembershipRecordRepository.Row;
import com.sairo.be.domain.office.repository.OfficeMembershipHistoryRepository;
import com.sairo.be.domain.office.repository.OfficeMembershipHistoryRepository.Actor;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.security.RoleGroup;
import com.sairo.be.global.support.AccountLock;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class MembershipApplicationService {

  private final MembershipRecordRepository repository;
  private final OfficeMembershipHistoryRepository historyRepository;
  private final JdbcClient jdbcClient;
  private final AdvisoryLock advisoryLock;
  private final OfficeMembershipLock officeLock;
  private final LegalNoticeService legalNoticeService;
  private final NotificationPublisher notificationPublisher;
  private final RequestRateLimiter rateLimiter;
  private final InternalTestOfficeMembers internalTestOffices;
  private final AccountLock accountLock;
  private final Clock clock;

  public MembershipApplicationService(
      MembershipRecordRepository repository,
      OfficeMembershipHistoryRepository historyRepository,
      JdbcClient jdbcClient,
      AdvisoryLock advisoryLock,
      OfficeMembershipLock officeLock,
      LegalNoticeService legalNoticeService,
      NotificationPublisher notificationPublisher,
      RequestRateLimiter rateLimiter,
      InternalTestOfficeMembers internalTestOffices,
      AccountLock accountLock,
      Clock clock) {
    this.repository = repository;
    this.historyRepository = historyRepository;
    this.jdbcClient = jdbcClient;
    this.advisoryLock = advisoryLock;
    this.officeLock = officeLock;
    this.legalNoticeService = legalNoticeService;
    this.notificationPublisher = notificationPublisher;
    this.rateLimiter = rateLimiter;
    this.internalTestOffices = internalTestOffices;
    this.accountLock = accountLock;
    this.clock = clock;
  }

  @Transactional
  public MembershipResultResponse create(
      Long userId, Long officeId, MembershipCreateRequest request) {
    OfficeMembershipRole role =
        MembershipRules.requestedRole(request.role(), request.qualificationNumber());
    MembershipRules.requireQualification(
        request.role(),
        role,
        request.qualificationNumber(),
        request.employmentReportConfirmed(),
        request.trainingConfirmed());
    rateLimiter.hit(OfficeRateLimits.MEMBERSHIP_APPLY_USER, String.valueOf(userId));
    requireVerifiedOffice(officeId);
    return open(userId, officeId, role, request);
  }

  @Transactional(readOnly = true)
  public MembershipStatusResponse latest(Long userId) {
    Row row =
        repository
            .latestOfUser(userId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    String officeName =
        jdbcClient
            .sql("SELECT name FROM office WHERE id = :id")
            .param("id", row.officeId())
            .query(String.class)
            .single();
    Instant now = clock.instant();
    boolean pending = row.status() == OfficeMembershipStatus.PENDING;
    boolean rejected = row.status() == OfficeMembershipStatus.REJECTED;
    boolean expired = pending && MembershipRules.isExpiredPending(row, now);
    return new MembershipStatusResponse(
        row.id(),
        row.officeId(),
        officeName,
        row.role().name(),
        RoleGroup.of(row.role().name()),
        expired ? OfficeMembershipStatus.EXPIRED.name() : row.status().name(),
        rejected ? row.rejectionReason() : null,
        rejected ? row.resolvedAt() != null : null,
        row.requestSource().name(),
        pending && !expired ? TimeRules.toDisplayOffset(MembershipRules.expiresAt(row)) : null,
        TimeRules.toDisplayOffset(row.invitationAcceptedAt()),
        TimeRules.toDisplayOffset(row.createdAt()),
        TimeRules.toDisplayOffset(row.updatedAt()),
        row.version());
  }

  @Transactional
  public MembershipResultResponse cancel(Long userId, Long membershipId) {
    officeLock.lockExclusive(owned(userId, membershipId).officeId());
    Row row = lockOwned(userId, membershipId);
    Instant now = clock.instant();
    MembershipRules.requireLivePending(row, now);
    repository.cancel(membershipId, now);
    historyRepository.insert(
        membershipId,
        row.status(),
        OfficeMembershipStatus.CANCELLED,
        Actor.APPLICANT,
        null,
        null,
        now);
    if (row.requestSource() == OfficeRequestSource.INVITE) {
      notificationPublisher.retract("INVITATION", "MEMBERSHIP", membershipId);
    }
    return MembershipMapper.toResult(repository.find(membershipId).orElseThrow());
  }

  @Transactional
  public MembershipResultResponse startReapplication(
      Long userId, Long membershipId, MembershipCreateRequest request) {
    Row peek = owned(userId, membershipId);
    officeLock.lockExclusive(peek.officeId());
    Row row = lockOwned(userId, membershipId);
    if (row.status() != OfficeMembershipStatus.REJECTED || row.resolvedAt() != null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    OfficeMembershipRole role =
        MembershipRules.requestedRole(request.role(), request.qualificationNumber());
    MembershipRules.requireQualification(
        request.role(),
        role,
        request.qualificationNumber(),
        request.employmentReportConfirmed(),
        request.trainingConfirmed());
    requireVerifiedOffice(row.officeId());
    repository.resolve(membershipId, clock.instant());
    return open(userId, row.officeId(), role, request);
  }

  @Transactional
  public MembershipInvitationAcceptResponse acceptInvitation(
      Long userId, Long membershipId, MembershipCreateRequest request) {
    Row peek = owned(userId, membershipId);
    officeLock.lockExclusive(peek.officeId());
    advisoryLock.lockSharedForTransaction("billing:internal-test-office:" + peek.officeId());
    Row row = lockOwned(userId, membershipId);
    Instant now = clock.instant();
    if (!MembershipRules.awaitsAcceptance(row)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    MembershipRules.requireLivePending(row, now);
    boolean internalTest = internalTestOffices.isInternalTest(row.officeId());
    if (internalTest && !internalTestOffices.isDesignatedStaff(row.officeId(), userId)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    LegalNotice legalNotice =
        legalNoticeService.requireMatch(
            LegalNoticeRoute.INVITE_ACCEPT, request.legalNoticeConfirmation());
    OfficeMembershipRole acceptedRole = row.role();
    if (!MembershipRules.isGenericStaff(request.role())) {
      MembershipRules.requestedRole(request.role(), request.qualificationNumber());
    }
    if (internalTest
        && (!MembershipRules.isGenericStaff(request.role())
            || MembershipRules.hasQualificationNumber(request.qualificationNumber())
            || request.employmentReportConfirmed() != null
            || request.trainingConfirmed() != null)) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    MembershipRules.requireQualification(
        request.role(),
        acceptedRole,
        request.qualificationNumber(),
        request.employmentReportConfirmed(),
        request.trainingConfirmed());
    repository.acceptInvitation(
        membershipId,
        MembershipRules.storedNumber(
            request.role(), acceptedRole, collectedQualificationNumber(request)),
        request.employmentReportConfirmed(),
        request.trainingConfirmed(),
        now);
    if (acceptedRole != row.role()) {
      repository.changeRole(membershipId, acceptedRole, now);
    }
    legalNoticeService.record(userId, legalNotice, row.officeId());
    Row updated = repository.find(membershipId).orElseThrow();
    publishApprovalNeeded(membershipId, updated.officeId(), userId, updated.role());
    return new MembershipInvitationAcceptResponse(
        membershipId,
        TimeRules.toDisplayOffset(updated.invitationAcceptedAt()),
        updated.officeId(),
        TimeRules.toDisplayOffset(updated.createdAt()),
        TimeRules.toDisplayOffset(updated.updatedAt()),
        updated.version());
  }

  private String collectedQualificationNumber(MembershipCreateRequest request) {
    return legalNoticeService.isEnforced() ? null : request.qualificationNumber();
  }

  private MembershipResultResponse open(
      Long userId, Long officeId, OfficeMembershipRole role, MembershipCreateRequest request) {
    LegalNotice legalNotice =
        legalNoticeService.requireMatch(
            LegalNoticeRoute.STAFF_REQUEST, request.legalNoticeConfirmation());
    officeLock.lockExclusive(officeId);
    advisoryLock.lockSharedForTransaction("billing:internal-test-office:" + officeId);
    requireVerifiedOffice(officeId);
    advisoryLock.lockForTransaction("membership:user:" + userId);
    accountLock.requireActive(userId);
    List<String> open =
        jdbcClient
            .sql(
                "SELECT status FROM office_membership WHERE user_id = :user AND status IN"
                    + " ('APPROVED','PENDING','SUSPENDED')")
            .param("user", userId)
            .query(String.class)
            .list();
    if (!open.isEmpty()) {
      throw new BusinessException(ErrorCode.PENDING_MEMBERSHIP_EXISTS);
    }
    Instant now = clock.instant();
    long id;
    try {
      id =
          repository.insertPending(
              officeId,
              userId,
              role,
              OfficeRequestSource.REQUEST,
              null,
              MembershipRules.normalizedNumber(role, collectedQualificationNumber(request)),
              request.employmentReportConfirmed(),
              request.trainingConfirmed(),
              now);
    } catch (DataIntegrityViolationException e) {
      throw new BusinessException(ErrorCode.PENDING_MEMBERSHIP_EXISTS);
    }
    historyRepository.insert(
        id, null, OfficeMembershipStatus.PENDING, Actor.APPLICANT, null, null, now);
    legalNoticeService.record(userId, legalNotice, officeId);
    publishApprovalNeeded(id, officeId, userId, role);
    return MembershipMapper.toResult(repository.find(id).orElseThrow());
  }

  private void publishApprovalNeeded(
      long membershipId, Long officeId, Long userId, OfficeMembershipRole role) {
    String applicantName =
        jdbcClient
            .sql("SELECT name FROM app_user WHERE id = :id")
            .param("id", userId)
            .query(String.class)
            .single();
    notificationPublisher.publishToOwners(
        officeId,
        new Notice(
            officeId,
            null,
            "MEMBERSHIP_APPROVAL_NEEDED",
            MembershipNotices.approvalNeeded(applicantName, role),
            "MEMBERSHIP",
            membershipId));
  }

  private void requireVerifiedOffice(Long officeId) {
    Long found =
        jdbcClient
            .sql(
                "SELECT count(*) FROM office_registration r JOIN office o ON o.id ="
                    + " r.resulting_office_id WHERE r.resulting_office_id = :id AND r.status ="
                    + " 'APPROVED' AND o.closed_at IS NULL AND o.internal_test_id IS NULL AND NOT"
                    + " billing_internal_test_office(o.id)")
            .param("id", officeId)
            .query(Long.class)
            .single();
    if (found == 0) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  private Row owned(Long userId, Long membershipId) {
    return repository
        .find(membershipId)
        .filter(found -> found.userId() == userId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private Row lockOwned(Long userId, Long membershipId) {
    Row row =
        repository
            .lock(membershipId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (row.userId() != userId) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    return row;
  }
}
