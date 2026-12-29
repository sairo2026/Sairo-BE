package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.entity.OfficeRequestSource;
import com.sairo.be.domain.office.repository.MembershipInvitationRepository;
import com.sairo.be.domain.office.repository.MembershipInvitationRepository.OpenMembership;
import com.sairo.be.domain.office.repository.MembershipInvitationRepository.Row;
import com.sairo.be.domain.office.repository.MembershipRecordRepository;
import com.sairo.be.domain.office.repository.OfficeMembershipHistoryRepository;
import com.sairo.be.domain.office.repository.OfficeMembershipHistoryRepository.Actor;
import com.sairo.be.global.port.CoOwnerAuthority.Permission;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.OfficeMembershipLock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class MembershipInvitationProcessor {

  public record Prepared(long invitationId, Instant claimedUntil, MailMessage mail) {}

  private static final Duration RETRY_INTERVAL = Duration.ofMinutes(5);
  private static final Duration RETENTION = Duration.ofDays(30);
  private static final int BATCH = 50;
  private static final int PURGE_BATCH = 500;

  private final MembershipInvitationRepository repository;
  private final MembershipRecordRepository membershipRepository;
  private final OfficeMembershipHistoryRepository historyRepository;
  private final OfficeMembershipLock officeLock;
  private final AdvisoryLock advisoryLock;
  private final InternalTestOfficeMembers internalTestOffices;
  private final CoOwnerAccess coOwners;
  private final OfficeWriteRestriction writeRestriction;
  private final NotificationPublisher notificationPublisher;
  private final JdbcClient jdbcClient;
  private final Clock clock;
  private final String frontendBaseUrl;

  public MembershipInvitationProcessor(
      MembershipInvitationRepository repository,
      MembershipRecordRepository membershipRepository,
      OfficeMembershipHistoryRepository historyRepository,
      OfficeMembershipLock officeLock,
      AdvisoryLock advisoryLock,
      InternalTestOfficeMembers internalTestOffices,
      CoOwnerAccess coOwners,
      OfficeWriteRestriction writeRestriction,
      NotificationPublisher notificationPublisher,
      JdbcClient jdbcClient,
      Clock clock,
      @Value("${app.frontend-base-url:http://localhost:3000}") String frontendBaseUrl) {
    this.repository = repository;
    this.membershipRepository = membershipRepository;
    this.historyRepository = historyRepository;
    this.officeLock = officeLock;
    this.advisoryLock = advisoryLock;
    this.internalTestOffices = internalTestOffices;
    this.coOwners = coOwners;
    this.writeRestriction = writeRestriction;
    this.notificationPublisher = notificationPublisher;
    this.jdbcClient = jdbcClient;
    this.clock = clock;
    this.frontendBaseUrl = frontendBaseUrl;
  }

  static boolean mayInvite(
      MembershipRecordRepository memberships,
      CoOwnerAccess coOwners,
      long officeId,
      long membershipId) {
    MembershipRecordRepository.Row caller = memberships.find(membershipId).orElse(null);
    return caller != null
        && caller.officeId() == officeId
        && caller.status() == OfficeMembershipStatus.APPROVED
        && (caller.role() == OfficeMembershipRole.OWNER
            || coOwners.allows(officeId, membershipId, Permission.STAFF));
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public Optional<Prepared> prepare(long invitationId) {
    Long officeId = repository.officeOf(invitationId).orElse(null);
    if (officeId == null) {
      return Optional.empty();
    }
    officeLock.lockExclusive(officeId);
    Row row = repository.lock(invitationId).orElse(null);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    if (row == null
        || row.processedAt() != null
        || row.cancelledAt() != null
        || row.nextAttemptAt().isAfter(now)) {
      return Optional.empty();
    }
    Optional<MailMessage> mail = decide(row, now);
    if (mail.isEmpty()) {
      repository.settle(invitationId, now);
      return Optional.empty();
    }
    Instant claimedUntil = now.plus(RETRY_INTERVAL);
    repository.postpone(invitationId, claimedUntil);
    return Optional.of(new Prepared(invitationId, claimedUntil, mail.get()));
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void delivered(Prepared prepared) {
    repository.settleDelivered(prepared.invitationId(), prepared.claimedUntil(), clock.instant());
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void postpone(long invitationId) {
    repository.postpone(invitationId, clock.instant().plus(RETRY_INTERVAL));
  }

  @Transactional(readOnly = true)
  public List<Long> due() {
    return repository.due(clock.instant(), BATCH);
  }

  @Transactional
  public int purge() {
    return repository.purgeExpiredBefore(clock.instant().minus(RETENTION), PURGE_BATCH);
  }

  private Optional<MailMessage> decide(Row row, Instant now) {
    long officeId = row.officeId();
    if (!mayInvite(membershipRepository, coOwners, officeId, row.invitedByMembershipId())
        || writeRestriction.restricted(officeId)
        || !row.expiresAt().isAfter(now)) {
      return Optional.empty();
    }
    if (row.membershipId() != null) {
      boolean waiting =
          row.membershipStatus() == OfficeMembershipStatus.PENDING
              && row.membershipAcceptedAt() == null;
      return waiting ? Optional.of(invitationMail(row)) : Optional.empty();
    }
    advisoryLock.lockSharedForTransaction("billing:internal-test-office:" + officeId);
    Long userId = repository.verifiedUser(row.email()).orElse(null);
    if (userId == null
        || (internalTestOffices.isInternalTest(officeId)
            && (!row.genericStaff() || !internalTestOffices.isDesignatedStaff(officeId, userId)))) {
      return Optional.empty();
    }
    advisoryLock.lockForTransaction("membership:user:" + userId);
    OpenMembership open = repository.openMembership(userId, officeId).orElse(null);
    if (open == null) {
      return Optional.of(create(row, userId, now));
    }
    if (open.officeId() != officeId) {
      return Optional.of(
          MembershipNotices.invitationBlockedMail(row.email(), officeName(officeId)));
    }
    return renew(row, open, now);
  }

  private MailMessage create(Row row, long userId, Instant now) {
    membershipRepository
        .unresolvedRejection(row.officeId(), userId)
        .ifPresent(rejected -> membershipRepository.resolve(rejected, now));
    long membershipId =
        membershipRepository.insertPending(
            row.officeId(),
            userId,
            row.role(),
            OfficeRequestSource.INVITE,
            row.expiresAt(),
            null,
            null,
            null,
            row.requestedAt());
    historyRepository.insert(
        membershipId,
        null,
        OfficeMembershipStatus.PENDING,
        Actor.OWNER,
        row.invitedByMembershipId(),
        null,
        now);
    repository.link(row.id(), membershipId);
    notificationPublisher.publishToMembership(
        membershipId,
        new Notice(
            row.officeId(),
            userId,
            "INVITATION",
            MembershipNotices.invitation(officeName(row.officeId()), row.role()),
            "MEMBERSHIP",
            membershipId));
    return invitationMail(row);
  }

  private Optional<MailMessage> renew(Row row, OpenMembership open, Instant now) {
    boolean invited = open.source() == OfficeRequestSource.INVITE;
    if (open.status() == OfficeMembershipStatus.PENDING && !invited) {
      return Optional.empty();
    }
    repository.link(row.id(), open.id());
    if (open.status() != OfficeMembershipStatus.PENDING || open.acceptedAt() != null) {
      return Optional.empty();
    }
    if (open.role() != row.role()) {
      membershipRepository.changeRole(open.id(), row.role(), now);
    }
    membershipRepository.extendInvitation(open.id(), row.expiresAt(), now);
    return Optional.of(invitationMail(row));
  }

  private MailMessage invitationMail(Row row) {
    return MembershipNotices.invitationMail(
        row.email(), officeName(row.officeId()), frontendBaseUrl);
  }

  private String officeName(long officeId) {
    return jdbcClient
        .sql("SELECT name FROM office WHERE id = :id")
        .param("id", officeId)
        .query(String.class)
        .single();
  }
}
