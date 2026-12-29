package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.dto.request.MembershipInviteRequest;
import com.sairo.be.domain.office.dto.response.MembershipInvitationResponse;
import com.sairo.be.domain.office.dto.response.OfficeInvitationResponses.OfficeInvitationItem;
import com.sairo.be.domain.office.dto.response.OfficeInvitationResponses.OfficeInvitationList;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.repository.MembershipInvitationRepository;
import com.sairo.be.domain.office.repository.MembershipInvitationRepository.Row;
import com.sairo.be.domain.office.repository.MembershipRecordRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.RoleGroup;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class MembershipInvitationService {

  private static final int DEFAULT_SIZE = 20;
  private static final int MAX_SIZE = 100;
  private static final long HIDDEN_MEMBERSHIP_ID = 0L;

  private enum Status {
    SENT,
    ACCEPTED,
    CANCELLED,
    EXPIRED
  }

  private final MembershipInvitationRepository repository;
  private final MembershipRecordRepository membershipRepository;
  private final MembershipDecisionService decisionService;
  private final MembershipInvitationDispatcher dispatcher;
  private final CoOwnerAccess coOwners;
  private final OfficeWriteRestriction writeRestriction;
  private final RequestRateLimiter rateLimiter;
  private final Clock clock;

  public MembershipInvitationService(
      MembershipInvitationRepository repository,
      MembershipRecordRepository membershipRepository,
      MembershipDecisionService decisionService,
      MembershipInvitationDispatcher dispatcher,
      CoOwnerAccess coOwners,
      OfficeWriteRestriction writeRestriction,
      RequestRateLimiter rateLimiter,
      Clock clock) {
    this.repository = repository;
    this.membershipRepository = membershipRepository;
    this.decisionService = decisionService;
    this.dispatcher = dispatcher;
    this.coOwners = coOwners;
    this.writeRestriction = writeRestriction;
    this.rateLimiter = rateLimiter;
    this.clock = clock;
  }

  @Transactional
  public MembershipInvitationResponse invite(
      StaffPrincipal inviter, MembershipInviteRequest request) {
    if (!MembershipInvitationProcessor.mayInvite(
            membershipRepository, coOwners, inviter.officeId(), inviter.membershipId())
        || writeRestriction.restricted(inviter.officeId())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    OfficeMembershipRole role = MembershipRules.invitedRole(request.role());
    String email = request.email().strip().toLowerCase(Locale.ROOT);
    rateLimiter.hit(OfficeRateLimits.INVITE_OFFICE, String.valueOf(inviter.officeId()));
    rateLimiter.hit(OfficeRateLimits.INVITE_ADDRESS, inviter.officeId() + ":" + email);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    Instant expiresAt = now.plus(MembershipRules.INVITATION_VALIDITY);
    long id =
        repository.accept(
            inviter.officeId(),
            email,
            role,
            MembershipRules.isGenericStaff(request.role()),
            inviter.membershipId(),
            now,
            expiresAt);
    dispatcher.dispatchAfterCommit(id);
    return new MembershipInvitationResponse(
        HIDDEN_MEMBERSHIP_ID,
        TimeRules.toDisplayOffset(expiresAt),
        OfficeMembershipStatus.PENDING.name(),
        role.name(),
        RoleGroup.of(role.name()),
        inviter.officeId(),
        TimeRules.toDisplayOffset(now),
        TimeRules.toDisplayOffset(now),
        1L,
        id);
  }

  @Transactional(readOnly = true)
  public OfficeInvitationList list(StaffPrincipal principal, Long beforeId, Integer size) {
    int limit = size == null ? DEFAULT_SIZE : size;
    if (limit < 1 || limit > MAX_SIZE) {
      throw MembershipRules.invalid(
          "size", FieldErrorCode.INVALID_VALUE, "1부터 " + MAX_SIZE + "까지 보낼 수 있습니다.");
    }
    List<Row> rows = repository.page(principal.officeId(), beforeId, limit + 1);
    boolean more = rows.size() > limit;
    List<Row> page = more ? rows.subList(0, limit) : rows;
    Instant now = clock.instant();
    return new OfficeInvitationList(
        page.stream().map(row -> toItem(row, now)).toList(), more ? page.getLast().id() : null);
  }

  @Transactional
  public OfficeInvitationItem cancel(StaffPrincipal principal, long invitationId) {
    Row row = lockInOffice(principal, invitationId);
    if (row.membershipId() != null) {
      membershipRepository.lock(row.membershipId());
      row = lockInOffice(principal, invitationId);
    }
    Instant now = clock.instant();
    Status status = statusOf(row, now);
    if (status == Status.CANCELLED) {
      return toItem(row, now);
    }
    if (status != Status.SENT) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    repository.cancel(invitationId, now);
    if (row.membershipId() != null) {
      decisionService.cancelInvitation(principal, row.membershipId());
    }
    return toItem(lockInOffice(principal, invitationId), now);
  }

  private Row lockInOffice(StaffPrincipal principal, long invitationId) {
    return repository
        .lock(invitationId)
        .filter(row -> row.officeId() == principal.officeId())
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private static OfficeInvitationItem toItem(Row row, Instant now) {
    return new OfficeInvitationItem(
        row.id(),
        row.email(),
        row.role().name(),
        RoleGroup.of(row.role().name()),
        statusOf(row, now).name(),
        TimeRules.toDisplayOffset(row.requestedAt()),
        TimeRules.toDisplayOffset(expiresAt(row)));
  }

  private static Status statusOf(Row row, Instant now) {
    if (row.cancelledAt() != null || row.membershipStatus() == OfficeMembershipStatus.CANCELLED) {
      return Status.CANCELLED;
    }
    if (row.membershipStatus() == OfficeMembershipStatus.EXPIRED) {
      return Status.EXPIRED;
    }
    boolean accepted =
        row.membershipStatus() != null
            && (row.membershipStatus() != OfficeMembershipStatus.PENDING
                || row.membershipAcceptedAt() != null);
    if (accepted) {
      return Status.ACCEPTED;
    }
    return expiresAt(row).isAfter(now) ? Status.SENT : Status.EXPIRED;
  }

  private static Instant expiresAt(Row row) {
    return row.membershipStatus() == OfficeMembershipStatus.PENDING
            && row.membershipExpiresAt() != null
        ? row.membershipExpiresAt()
        : row.expiresAt();
  }
}
