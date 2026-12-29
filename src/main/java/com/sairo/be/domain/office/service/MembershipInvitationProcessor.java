package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.entity.OfficeRequestSource;
import com.sairo.be.domain.office.repository.MembershipInvitationRepository;
import com.sairo.be.domain.office.repository.MembershipInvitationRepository.Ref;
import com.sairo.be.domain.office.repository.MembershipInvitationRepository.Row;
import com.sairo.be.domain.office.repository.MembershipRecordRepository;
import com.sairo.be.domain.office.repository.OfficeMembershipHistoryRepository;
import com.sairo.be.domain.office.repository.OfficeMembershipHistoryRepository.Actor;
import com.sairo.be.global.port.CoOwnerAuthority.Permission;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.support.AccountLock;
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

  public record Prepared(Ref ref, MailMessage mail) {}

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
  private final OfficeWriteRestriction writeRestriction;
  private final NotificationPublisher notificationPublisher;
  private final JdbcClient jdbcClient;
  private final AccountLock accountLock;
  private final CoOwnerAccess coOwners;
  private final Clock clock;
  private final String frontendBaseUrl;

  public MembershipInvitationProcessor(
      MembershipInvitationRepository repository,
      MembershipRecordRepository membershipRepository,
      OfficeMembershipHistoryRepository historyRepository,
      OfficeMembershipLock officeLock,
      AdvisoryLock advisoryLock,
      InternalTestOfficeMembers internalTestOffices,
      OfficeWriteRestriction writeRestriction,
      NotificationPublisher notificationPublisher,
      JdbcClient jdbcClient,
      AccountLock accountLock,
      CoOwnerAccess coOwners,
      Clock clock,
      @Value("${app.frontend-base-url:http://localhost:3000}") String frontendBaseUrl) {
    this.repository = repository;
    this.membershipRepository = membershipRepository;
    this.historyRepository = historyRepository;
    this.officeLock = officeLock;
    this.advisoryLock = advisoryLock;
    this.internalTestOffices = internalTestOffices;
    this.writeRestriction = writeRestriction;
    this.notificationPublisher = notificationPublisher;
    this.jdbcClient = jdbcClient;
    this.accountLock = accountLock;
    this.coOwners = coOwners;
    this.clock = clock;
    this.frontendBaseUrl = frontendBaseUrl;
  }

  boolean mayInvite(long officeId, long membershipId) {
    MembershipRecordRepository.Row caller = membershipRepository.find(membershipId).orElse(null);
    return caller != null
        && caller.officeId() == officeId
        && caller.status() == OfficeMembershipStatus.APPROVED
        && (caller.role() == OfficeMembershipRole.OWNER
            || coOwners.allows(officeId, membershipId, Permission.STAFF));
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public Optional<Prepared> prepare(Ref ref) {
    Long officeId = repository.officeOf(ref.id()).orElse(null);
    if (officeId == null) {
      return Optional.empty();
    }
    officeLock.lockExclusive(officeId);
    Row row = repository.lock(ref.id()).orElse(null);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    if (row == null
        || row.generation() != ref.generation()
        || row.processedAt() != null
        || row.cancelledAt() != null
        || row.nextAttemptAt().isAfter(now)) {
      return Optional.empty();
    }
    Decision decision = decide(row, now);
    if (decision.mail() == null && !decision.retry()) {
      repository.settle(ref, now);
      return Optional.empty();
    }
    repository.postpone(ref, now.plus(RETRY_INTERVAL));
    return Optional.ofNullable(decision.mail()).map(mail -> new Prepared(ref, withKey(mail, ref)));
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void delivered(Ref ref) {
    repository.settle(ref, clock.instant());
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void postpone(Ref ref) {
    repository.postpone(ref, clock.instant().plus(RETRY_INTERVAL));
  }

  @Transactional(readOnly = true)
  public List<Ref> due() {
    return repository.due(clock.instant(), BATCH);
  }

  @Transactional
  public List<Ref> abandonExhausted() {
    return repository.abandonExhausted(clock.instant());
  }

  @Transactional
  public int purge() {
    return repository.purgeExpiredBefore(clock.instant().minus(RETENTION), PURGE_BATCH);
  }

  private static MailMessage withKey(MailMessage mail, Ref ref) {
    return new MailMessage(
            mail.to(),
            mail.subject(),
            mail.body(),
            "office-invitation/" + ref.id() + "/" + ref.generation())
        .withEventCode(mail.eventCode());
  }

  private record Decision(MailMessage mail, boolean retry) {

    static final Decision NOTHING = new Decision(null, false);
    static final Decision RETRY = new Decision(null, true);

    static Decision send(MailMessage mail) {
      return new Decision(mail, true);
    }
  }

  private Decision decide(Row row, Instant now) {
    long officeId = row.officeId();
    if (!mayInvite(officeId, row.invitedByMembershipId())
        || writeRestriction.restricted(officeId)
        || !row.expiresAt().isAfter(now)) {
      return Decision.NOTHING;
    }
    advisoryLock.lockSharedForTransaction("billing:internal-test-office:" + officeId);
    Long userId = repository.verifiedUser(row.email()).orElse(null);
    if (userId == null
        || (internalTestOffices.isInternalTest(officeId)
            && (!row.genericStaff() || !internalTestOffices.isDesignatedStaff(officeId, userId)))) {
      return Decision.NOTHING;
    }
    advisoryLock.lockForTransaction("membership:user:" + userId);
    if (!accountLock.ownsVerifiedEmail(userId, row.email())) {
      return Decision.RETRY;
    }
    if (row.membershipId() != null) {
      MembershipRecordRepository.Row linked =
          membershipRepository.lock(row.membershipId()).orElseThrow();
      if (linked.userId() == userId) {
        return renew(row, linked, now);
      }
    }
    MembershipRecordRepository.Row open =
        repository.lockOpenMembership(userId).flatMap(membershipRepository::find).orElse(null);
    if (open == null) {
      return Decision.send(create(row, userId, now));
    }
    if (open.officeId() != officeId) {
      return Decision.send(
          MembershipNotices.invitationBlockedMail(row.email(), officeName(officeId)));
    }
    if (MembershipRules.awaitsAcceptance(open)) {
      repository.link(row.id(), open.id());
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

  private Decision renew(Row row, MembershipRecordRepository.Row membership, Instant now) {
    if (!MembershipRules.awaitsAcceptance(membership)) {
      return Decision.NOTHING;
    }
    if (membership.role() != row.role()) {
      membershipRepository.changeRole(membership.id(), row.role(), now);
    }
    if (!row.expiresAt().equals(membership.invitationExpiresAt())) {
      membershipRepository.extendInvitation(membership.id(), row.expiresAt(), now);
    }
    return Decision.send(invitationMail(row));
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
