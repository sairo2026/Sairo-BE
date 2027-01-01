package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.entity.AccessCondition;
import com.sairo.be.domain.auth.repository.AccessContextQueryRepository;
import com.sairo.be.domain.auth.repository.AccessContextQueryRepository.ApprovedRow;
import com.sairo.be.domain.auth.repository.AccessContextQueryRepository.InactiveMembershipRow;
import com.sairo.be.domain.auth.repository.AccessContextQueryRepository.OpenRegistrationRow;
import com.sairo.be.domain.auth.repository.AccessContextQueryRepository.RejectionRow;
import com.sairo.be.domain.auth.repository.AccessContextQueryRepository.SubscriptionRow;
import com.sairo.be.domain.auth.service.AccessJudgement.OverdueReason;
import com.sairo.be.domain.auth.service.AccessJudgement.UnresolvedRejection;
import com.sairo.be.global.port.OfficeOverdueInvoice;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Service
public class AccessContextService {

  public static final Duration GRACE_PERIOD = Duration.ofDays(8);
  public static final Duration RETURN_PERIOD = Duration.ofDays(30);

  private final AccessContextQueryRepository queryRepository;
  private final OfficeOverdueInvoice overdueInvoice;
  private final TransactionTemplate readOnly;
  private final Clock clock;
  private final boolean revokedOfficeSettlementEnabled;

  public AccessContextService(
      AccessContextQueryRepository queryRepository,
      OfficeOverdueInvoice overdueInvoice,
      PlatformTransactionManager transactionManager,
      Clock clock,
      @Value("${sairo.billing.revoked-office-settlement-enabled:false}")
          boolean revokedOfficeSettlementEnabled) {
    this.queryRepository = queryRepository;
    this.overdueInvoice = overdueInvoice;
    this.readOnly = new TransactionTemplate(transactionManager);
    this.readOnly.setReadOnly(true);
    this.clock = clock;
    this.revokedOfficeSettlementEnabled = revokedOfficeSettlementEnabled;
  }

  public AccessJudgement judge(Long userId) {
    boolean joined = TransactionSynchronizationManager.isActualTransactionActive();
    AccessJudgement judgement = readOnly.execute(status -> judgeAccess(userId));
    if (joined
        || judgement.accessCondition() != AccessCondition.PAYMENT_OVERDUE
        || !"OWNER".equals(judgement.role())) {
      return judgement;
    }
    return judgement.withOverdueReason(overdueReason(judgement));
  }

  private AccessJudgement judgeAccess(Long userId) {
    Optional<ApprovedRow> approved = queryRepository.findApprovedMembership(userId);
    if (approved.isPresent()) {
      return judgeApproved(approved.get());
    }
    return judgeWithoutOffice(userId);
  }

  private AccessJudgement judgeApproved(ApprovedRow approved) {
    Long officeId = approved.officeId();
    String role = approved.role();
    Optional<SubscriptionRow> subscription = queryRepository.findSubscription(officeId);
    if (queryRepository.isOfficeRegistrationRevoked(officeId)
        && subscription.filter(this::inReturnPeriod).isEmpty()) {
      return approvedResult(AccessCondition.AUTH_REVOKED, officeId, role, null, null, "REVOKED");
    }
    if (subscription.isEmpty() || "PRE_PAYMENT".equals(subscription.get().status())) {
      return approvedResult(AccessCondition.VERIFIED_UNPAID, officeId, role, null, null, null);
    }
    SubscriptionRow row = subscription.get();
    Instant now = clock.instant();
    return switch (row.status()) {
      case "PAST_DUE_GRACE" ->
          approvedResult(
              AccessCondition.ACTIVE,
              officeId,
              role,
              row.pastDueSince() == null ? null : row.pastDueSince().plus(GRACE_PERIOD),
              null,
              null);
      case "PAST_DUE_RESTRICTED" -> overdue(officeId, role, null);
      case "SUSPENDED" ->
          approvedResult(
              AccessCondition.AUTH_REVOKED, officeId, role, null, null, "REVERIFICATION_SUSPENDED");
      case "ENDED" -> judgeEnded(officeId, role, row, now);
      default -> approvedResult(AccessCondition.ACTIVE, officeId, role, null, null, null);
    };
  }

  private boolean inReturnPeriod(SubscriptionRow row) {
    return revokedOfficeSettlementEnabled
        && "ENDED".equals(row.status())
        && row.endedAt() != null
        && clock.instant().isBefore(row.endedAt().plus(RETURN_PERIOD));
  }

  private AccessJudgement judgeEnded(Long officeId, String role, SubscriptionRow row, Instant now) {
    Instant returnEnds = row.endedAt() == null ? now : row.endedAt().plus(RETURN_PERIOD);
    if (now.isBefore(returnEnds)) {
      return overdue(officeId, role, returnEnds);
    }
    return approvedResult(AccessCondition.RETURN_EXPIRED, officeId, role, null, null, null);
  }

  private AccessJudgement overdue(Long officeId, String role, Instant returnPeriodEndsAt) {
    return new AccessJudgement(
        AccessCondition.PAYMENT_OVERDUE,
        officeId,
        role,
        null,
        null,
        null,
        null,
        returnPeriodEndsAt,
        null,
        null,
        null);
  }

  private OverdueReason overdueReason(AccessJudgement judgement) {
    try {
      return switch (overdueInvoice.state(judgement.officeId())) {
        case UNPAID -> OverdueReason.UNPAID;
        case ENDED ->
            judgement.returnPeriodEndsAt() == null ? null : OverdueReason.SUBSCRIPTION_ENDED;
        case UNDETERMINED -> null;
      };
    } catch (RuntimeException e) {
      log.warn("이용 제한의 까닭을 확인하지 못해 비워 둡니다. officeId={}", judgement.officeId(), e);
      return null;
    }
  }

  private AccessJudgement approvedResult(
      AccessCondition condition,
      Long officeId,
      String role,
      Instant graceUntil,
      Instant returnPeriodEndsAt,
      String restrictionReason) {
    return new AccessJudgement(
        condition,
        officeId,
        role,
        null,
        null,
        null,
        graceUntil,
        returnPeriodEndsAt,
        null,
        restrictionReason,
        null);
  }

  private AccessJudgement judgeWithoutOffice(Long userId) {
    Long pendingMembershipId = queryRepository.findPendingMembershipId(userId).orElse(null);
    Optional<OpenRegistrationRow> registration = queryRepository.findOpenRegistration(userId);
    Long pendingRegistrationId = registration.map(OpenRegistrationRow::id).orElse(null);
    UnresolvedRejection rejection =
        queryRepository
            .findUnresolvedRegistrationRejection(userId)
            .or(() -> queryRepository.findUnresolvedMembershipRejection(userId))
            .map(this::toRejection)
            .orElse(null);

    if (registration.isPresent() && !"DRAFT".equals(registration.get().status())) {
      return withoutOffice(
          AccessCondition.OFFICE_UNDER_REVIEW,
          pendingRegistrationId,
          pendingMembershipId,
          rejection,
          null);
    }
    if (registration.isPresent() || pendingMembershipId != null) {
      return withoutOffice(
          AccessCondition.PRE_VERIFICATION,
          pendingRegistrationId,
          pendingMembershipId,
          rejection,
          null);
    }
    Optional<InactiveMembershipRow> inactive = queryRepository.findLatestInactiveMembership(userId);
    if (inactive.isPresent() && rejection == null) {
      return withoutOffice(
          AccessCondition.REMOVED, null, null, null, removalReason(inactive.get()));
    }
    return withoutOffice(AccessCondition.PRE_VERIFICATION, null, null, rejection, null);
  }

  private String removalReason(InactiveMembershipRow row) {
    if ("SUSPENDED".equals(row.status())) {
      return "SUSPENDED";
    }
    return "SELF".equals(row.revokedByType()) ? "RESIGNED" : "REMOVED";
  }

  private UnresolvedRejection toRejection(RejectionRow row) {
    return new UnresolvedRejection(row.type(), row.reason());
  }

  private AccessJudgement withoutOffice(
      AccessCondition condition,
      Long pendingRegistrationId,
      Long pendingMembershipId,
      UnresolvedRejection rejection,
      String removalReason) {
    return new AccessJudgement(
        condition,
        null,
        null,
        pendingRegistrationId,
        pendingMembershipId,
        rejection,
        null,
        null,
        null,
        null,
        removalReason);
  }
}
