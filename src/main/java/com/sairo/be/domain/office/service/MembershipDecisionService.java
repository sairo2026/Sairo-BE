package com.sairo.be.domain.office.service;

import com.sairo.be.domain.legal.dto.request.LegalNoticeConfirmationInput;
import com.sairo.be.domain.legal.service.LegalNoticeCatalog.LegalNotice;
import com.sairo.be.domain.legal.service.LegalNoticeService;
import com.sairo.be.domain.office.dto.request.MembershipInviteRequest;
import com.sairo.be.domain.office.dto.response.MembershipDetailResponse;
import com.sairo.be.domain.office.dto.response.MembershipInvitationResponse;
import com.sairo.be.domain.office.dto.response.MembershipResultResponse;
import com.sairo.be.domain.office.entity.MemberLegalIdentity;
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
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.port.ContractAssignments;
import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.MemberWorkHandover.WorkKind;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.RoleGroup;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AccountLock;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.AfterCommit;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.WithdrawnMemberDisplay;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class MembershipDecisionService {

  private final MembershipRecordRepository repository;
  private final OfficeMembershipHistoryRepository historyRepository;
  private final DeputyQuotaService quotaService;
  private final MemberSessionRefreshService sessionRefreshService;
  private final JdbcClient jdbcClient;
  private final AdvisoryLock advisoryLock;
  private final OfficeMembershipLock officeLock;
  private final LegalNoticeService legalNoticeService;
  private final MailSender mailSender;
  private final NotificationPublisher notificationPublisher;
  private final ContractAssignments contractAssignments;
  private final MemberWorkHandoverService workHandoverService;
  private final OfficeWriteRestriction writeRestriction;
  private final AccountLock accountLock;
  private final Clock clock;
  private final String frontendBaseUrl;
  private final InternalTestOfficeMembers internalTestOffices;
  private final InvitationPrivacy invitationPrivacy;
  private final boolean resultNoticeEnabled;
  private final CoOwnerAccess coOwners;

  public MembershipDecisionService(
      MembershipRecordRepository repository,
      OfficeMembershipHistoryRepository historyRepository,
      DeputyQuotaService quotaService,
      MemberSessionRefreshService sessionRefreshService,
      JdbcClient jdbcClient,
      AdvisoryLock advisoryLock,
      OfficeMembershipLock officeLock,
      LegalNoticeService legalNoticeService,
      MailSender mailSender,
      NotificationPublisher notificationPublisher,
      AccountLock accountLock,
      Clock clock,
      ContractAssignments contractAssignments,
      MemberWorkHandoverService workHandoverService,
      OfficeWriteRestriction writeRestriction,
      InternalTestOfficeMembers internalTestOffices,
      InvitationPrivacy invitationPrivacy,
      CoOwnerAccess coOwners,
      @Value("${app.frontend-base-url:http://localhost:3000}") String frontendBaseUrl,
      @Value("${sairo.membership.result-notice.enabled:false}") boolean resultNoticeEnabled) {
    this.invitationPrivacy = invitationPrivacy;
    this.resultNoticeEnabled = resultNoticeEnabled;
    this.repository = repository;
    this.historyRepository = historyRepository;
    this.quotaService = quotaService;
    this.sessionRefreshService = sessionRefreshService;
    this.jdbcClient = jdbcClient;
    this.advisoryLock = advisoryLock;
    this.officeLock = officeLock;
    this.legalNoticeService = legalNoticeService;
    this.mailSender = mailSender;
    this.notificationPublisher = notificationPublisher;
    this.accountLock = accountLock;
    this.clock = clock;
    this.contractAssignments = contractAssignments;
    this.workHandoverService = workHandoverService;
    this.writeRestriction = writeRestriction;
    this.internalTestOffices = internalTestOffices;
    this.coOwners = coOwners;
    this.frontendBaseUrl = frontendBaseUrl;
  }

  @Transactional
  public MembershipResultResponse approve(StaffPrincipal owner, Long membershipId) {
    return approve(owner, membershipId, null);
  }

  @Transactional(noRollbackFor = BusinessException.class)
  public MembershipResultResponse approve(
      StaffPrincipal owner, Long membershipId, String legalStatus) {
    return approve(owner, membershipId, legalStatus, null);
  }

  @Transactional(noRollbackFor = BusinessException.class)
  public MembershipResultResponse approve(
      StaffPrincipal owner,
      Long membershipId,
      String legalStatus,
      LegalNoticeConfirmationInput legalNoticeConfirmation) {
    MemberLegalIdentity legalIdentity = LegalIdentityRules.parseApprovalStatus(legalStatus);
    boolean declaredAssistant = legalIdentity == MemberLegalIdentity.ASSISTANT;
    officeLock.lockExclusive(owner.officeId());
    advisoryLock.lockForTransaction("membership-quota:" + owner.officeId());
    advisoryLock.lockSharedForTransaction("billing:internal-test-office:" + owner.officeId());
    Row row = lockInOffice(owner, membershipId);
    Instant now = clock.instant();
    requireDecidable(row, now);
    if (internalTestOffices.isInternalTest(owner.officeId())
        && (row.requestSource() != OfficeRequestSource.INVITE
            || !internalTestOffices.isDesignatedStaff(owner.officeId(), row.userId())
            || (legalIdentity != null && legalIdentity != MemberLegalIdentity.UNCONFIRMED))) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    LegalIdentityRules.requireApprovalRoleMatch(legalIdentity, row.role());
    LegalNotice legalNotice =
        legalNoticeService.requireFirstApprovalMatch(
            owner.userId(), owner.officeId(), legalNoticeConfirmation);
    jdbcClient.sql("SAVEPOINT membership_approve").update();
    if (declaredAssistant
        && row.role() == OfficeMembershipRole.AGENT
        && quotaService.wouldExceedWithAdditionalDeputy(owner.officeId())) {
      throw new BusinessException(ErrorCode.DEPUTY_QUOTA_EXCEEDED);
    }
    boolean roleChanged = declaredAssistant && row.role() == OfficeMembershipRole.AGENT;
    if (roleChanged) {
      repository.changeRole(membershipId, OfficeMembershipRole.DEPUTY, now);
      row = lockInOffice(owner, membershipId);
    }
    try {
      MembershipRules.requireApprovableNumber(row.role(), row.qualificationNumber());
      if (row.role() == OfficeMembershipRole.DEPUTY
          && quotaService.wouldExceedWithAdditionalDeputy(owner.officeId())) {
        throw new BusinessException(ErrorCode.DEPUTY_QUOTA_EXCEEDED);
      }
    } catch (BusinessException e) {
      if (roleChanged) {
        jdbcClient.sql("ROLLBACK TO SAVEPOINT membership_approve").update();
      }
      throw e;
    }
    try {
      if (legalIdentity == null) {
        repository.approve(membershipId, now);
      } else {
        repository.approve(membershipId, now, legalIdentity, owner.membershipId());
      }
    } catch (DataIntegrityViolationException e) {
      jdbcClient.sql("ROLLBACK TO SAVEPOINT membership_approve").update();
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    historyRepository.insert(
        membershipId,
        OfficeMembershipStatus.PENDING,
        OfficeMembershipStatus.APPROVED,
        Actor.OWNER,
        owner.membershipId(),
        null,
        now);
    legalNoticeService.record(owner.userId(), legalNotice, owner.officeId());
    sessionRefreshService.refreshAfterCommit(row.userId());
    publishResult(
        row.userId(),
        MembershipNotices.approved(officeName(owner.officeId())),
        "MEMBERSHIP_APPROVED",
        "[사이로] 사무소 참여가 승인되었습니다");
    return MembershipMapper.toResult(repository.find(membershipId).orElseThrow());
  }

  @Transactional
  public MembershipResultResponse reject(StaffPrincipal owner, Long membershipId, String reason) {
    Row row = lockInOffice(owner, membershipId);
    Instant now = clock.instant();
    requireDecidable(row, now);
    repository.reject(membershipId, reason.strip(), now);
    historyRepository.insert(
        membershipId,
        OfficeMembershipStatus.PENDING,
        OfficeMembershipStatus.REJECTED,
        Actor.OWNER,
        owner.membershipId(),
        reason.strip(),
        now);
    publishResult(
        row.userId(),
        MembershipNotices.rejected(officeName(owner.officeId())),
        "MEMBERSHIP_REJECTED",
        "[사이로] 사무소 참여 요청이 거절되었습니다");
    return MembershipMapper.toResult(repository.find(membershipId).orElseThrow());
  }

  @Transactional
  public MembershipInvitationResponse invite(
      StaffPrincipal owner, MembershipInviteRequest request) {
    officeLock.lockExclusive(owner.officeId());
    requireApprovedOwner(owner);
    requireWritable(owner);
    OfficeMembershipRole role = MembershipRules.invitedRole(request.role());
    advisoryLock.lockSharedForTransaction("billing:internal-test-office:" + owner.officeId());
    Long targetUserId =
        jdbcClient
            .sql(
                "SELECT id FROM app_user WHERE lower(email) = lower(:email) AND account_status ="
                    + " 'ACTIVE' AND email_verified_at IS NOT NULL")
            .param("email", request.email().strip())
            .query(Long.class)
            .optional()
            .orElseThrow(MembershipDecisionService::inviteeNotFound);
    if (internalTestOffices.isInternalTest(owner.officeId())
        && (!MembershipRules.isGenericStaff(request.role())
            || !internalTestOffices.isDesignatedStaff(owner.officeId(), targetUserId))) {
      throw inviteeNotFound();
    }
    advisoryLock.lockForTransaction("membership:user:" + targetUserId);
    if (!accountLock.ownsVerifiedEmail(targetUserId, request.email().strip())) {
      throw inviteeNotFound();
    }
    Long open =
        jdbcClient
            .sql(
                "SELECT count(*) FROM office_membership WHERE user_id = :user AND status IN"
                    + " ('APPROVED','PENDING','SUSPENDED')")
            .param("user", targetUserId)
            .query(Long.class)
            .single();
    if (open > 0) {
      throw new BusinessException(ErrorCode.PENDING_MEMBERSHIP_EXISTS);
    }
    Instant now = clock.instant();
    repository
        .unresolvedRejection(owner.officeId(), targetUserId)
        .ifPresent(rejected -> repository.resolve(rejected, now));
    long id;
    try {
      id =
          repository.insertPending(
              owner.officeId(),
              targetUserId,
              role,
              OfficeRequestSource.INVITE,
              now.plus(MembershipRules.INVITATION_VALIDITY),
              null,
              null,
              null,
              now);
    } catch (DataIntegrityViolationException e) {
      throw new BusinessException(ErrorCode.PENDING_MEMBERSHIP_EXISTS);
    }
    historyRepository.insert(
        id, null, OfficeMembershipStatus.PENDING, Actor.OWNER, owner.membershipId(), null, now);
    sendInvitationMail(request.email().strip(), owner.officeId());
    publishInvitation(id, owner.officeId(), targetUserId, role);
    return MembershipMapper.toInvitation(repository.find(id).orElseThrow());
  }

  private static BusinessException inviteeNotFound() {
    return BusinessException.withFieldErrors(
        ErrorCode.RESOURCE_NOT_FOUND,
        List.of(
            new FieldErrorItem(
                "email",
                FieldErrorCode.INVALID_VALUE,
                "이 주소로는 초대할 수 없습니다. 상대방이 가입할 때 인증한 이메일인지 확인하거나, "
                    + "상대방에게 사무소를 검색해 참여를 요청해 달라고 알려 주세요.")));
  }

  private void requireApprovedOwner(StaffPrincipal owner) {
    Row caller = repository.find(owner.membershipId()).orElse(null);
    if (caller == null
        || caller.officeId() != owner.officeId()
        || caller.status() != OfficeMembershipStatus.APPROVED
        || (caller.role() != OfficeMembershipRole.OWNER && !coOwners.managesStaff(owner))) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private void requireWritable(StaffPrincipal owner) {
    if (writeRestriction.restricted(owner.officeId())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  @Transactional
  public MembershipResultResponse cancelInvitation(StaffPrincipal owner, Long membershipId) {
    officeLock.lockExclusive(owner.officeId());
    Row row = lockInOffice(owner, membershipId);
    requireInvitePending(row);
    cancelInvitation(owner, row, clock.instant());
    return MembershipMapper.toResult(repository.find(membershipId).orElseThrow());
  }

  void cancelInvitation(StaffPrincipal owner, Row row, Instant now) {
    long membershipId = row.id();
    repository.cancel(membershipId, now);
    historyRepository.insert(
        membershipId,
        OfficeMembershipStatus.PENDING,
        OfficeMembershipStatus.CANCELLED,
        Actor.OWNER,
        owner.membershipId(),
        null,
        now);
    notificationPublisher.retract("INVITATION", "MEMBERSHIP", membershipId);
  }

  @Transactional
  public MembershipInvitationResponse resendInvitation(StaffPrincipal owner, Long membershipId) {
    requireWritable(owner);
    officeLock.lockExclusive(owner.officeId());
    advisoryLock.lockSharedForTransaction("billing:internal-test-office:" + owner.officeId());
    Row row = lockInOffice(owner, membershipId);
    requireInvitePending(row);
    if (internalTestOffices.isClosedTo(owner.officeId(), row.userId())) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    Instant now = clock.instant();
    repository.extendInvitation(membershipId, now.plus(MembershipRules.INVITATION_VALIDITY), now);
    String email =
        jdbcClient
            .sql(
                "SELECT email FROM app_user WHERE id = :id AND account_status = 'ACTIVE' AND"
                    + " email_verified_at IS NOT NULL")
            .param("id", row.userId())
            .query(String.class)
            .optional()
            .orElse(null);
    if (email != null) {
      sendInvitationMail(email, owner.officeId());
    }
    return MembershipMapper.toInvitation(repository.find(membershipId).orElseThrow());
  }

  @Transactional(readOnly = true)
  public MembershipDetailResponse detail(StaffPrincipal owner, Long membershipId) {
    Row row =
        repository
            .find(membershipId)
            .filter(found -> found.officeId() == owner.officeId())
            .filter(invitationPrivacy::visible)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    var user =
        jdbcClient
            .sql("SELECT name, account_status FROM app_user WHERE id = :id")
            .param("id", row.userId())
            .query((rs, i) -> new String[] {rs.getString("name"), rs.getString("account_status")})
            .single();
    int aliasNumber =
        jdbcClient
            .sql("SELECT COALESCE(withdrawn_alias_no, 0) FROM office_membership WHERE id = :id")
            .param("id", membershipId)
            .query(Integer.class)
            .single();
    Integer alias = aliasNumber == 0 ? null : aliasNumber;
    long customers = workHandoverService.countOpen(WorkKind.CUSTOMER, row.officeId(), membershipId);
    long properties =
        workHandoverService.countOpen(WorkKind.PROPERTY, row.officeId(), membershipId);
    long contracts = contractAssignments.countOpen(row.officeId(), membershipId);
    long tasks = workHandoverService.countOpen(WorkKind.TASK, row.officeId(), membershipId);
    long visits = workHandoverService.countOpen(WorkKind.VISIT, row.officeId(), membershipId);
    return new MembershipDetailResponse(
        row.id(),
        row.officeId(),
        row.userId(),
        WithdrawnMemberDisplay.name("WITHDRAWN".equals(user[1]), user[0], alias),
        row.role().name(),
        RoleGroup.of(row.role().name()),
        row.status().name(),
        row.requestSource().name(),
        row.qualificationNumber(),
        row.employmentReportConfirmed(),
        row.trainingConfirmed(),
        row.status() == OfficeMembershipStatus.APPROVED,
        TimeRules.toDisplayOffset(row.approvedAt()),
        new MembershipDetailResponse.AssignedCounts(
            customers, properties, tasks, contracts, visits),
        TimeRules.toDisplayOffset(row.createdAt()),
        TimeRules.toDisplayOffset(row.updatedAt()),
        row.version(),
        row.legalIdentity(),
        TimeRules.toDisplayOffset(row.legalIdentityConfirmedAt()),
        LegalIdentityRules.needsConfirmation(
            row.status().name(), row.role().name(), row.legalIdentity()));
  }

  private void publishInvitation(
      long membershipId, Long officeId, Long userId, OfficeMembershipRole role) {
    notificationPublisher.publishToMembership(
        membershipId,
        new Notice(
            officeId,
            userId,
            "INVITATION",
            MembershipNotices.invitation(officeName(officeId), role),
            "MEMBERSHIP",
            membershipId));
  }

  private void publishResult(long userId, String message, String eventCode, String emailSubject) {
    if (!resultNoticeEnabled) {
      return;
    }
    notificationPublisher.publishWithoutFailingCaller(
        new Notice(
            null,
            userId,
            "MEMBERSHIP_RESULT",
            message,
            "NONE",
            null,
            eventCode,
            emailSubject,
            null));
  }

  private String officeName(long officeId) {
    return jdbcClient
        .sql("SELECT name FROM office WHERE id = :id")
        .param("id", officeId)
        .query(String.class)
        .single();
  }

  private void sendInvitationMail(String email, Long officeId) {
    MailMessage message =
        MembershipNotices.invitationMail(email, officeName(officeId), frontendBaseUrl);
    AfterCommit.run(() -> mailSender.send(message));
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

  private void requireDecidable(Row row, Instant now) {
    MembershipRules.requireLivePending(row, now);
    if (row.requestSource() == OfficeRequestSource.INVITE && row.invitationAcceptedAt() == null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  private void requireInvitePending(Row row) {
    if (row.requestSource() != OfficeRequestSource.INVITE
        || row.status() != OfficeMembershipStatus.PENDING
        || (invitationPrivacy.enabled() && !MembershipRules.awaitsAcceptance(row))) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }
}
