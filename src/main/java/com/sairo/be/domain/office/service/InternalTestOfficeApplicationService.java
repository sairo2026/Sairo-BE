package com.sairo.be.domain.office.service;

import com.sairo.be.domain.auth.entity.AccountStatus;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionPlan;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.legal.dto.request.LegalNoticeConfirmationInput;
import com.sairo.be.domain.legal.entity.LegalNoticeRoute;
import com.sairo.be.domain.legal.service.LegalNoticeService;
import com.sairo.be.domain.office.entity.Office;
import com.sairo.be.domain.office.entity.OfficeMembership;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.entity.OfficeRequestSource;
import com.sairo.be.domain.office.entity.RegistrationStatus;
import com.sairo.be.domain.office.repository.InternalTestOfficeApplicationRepository;
import com.sairo.be.domain.office.repository.InternalTestOfficeApplicationRepository.Application;
import com.sairo.be.domain.office.repository.OfficeMembershipHistoryRepository;
import com.sairo.be.domain.office.repository.OfficeMembershipHistoryRepository.Actor;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRegistrationRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class InternalTestOfficeApplicationService {

  private static final Duration INVITATION_VALIDITY = Duration.ofHours(48);
  private static final String AUDIT_TARGET = "INTERNAL_TEST_OFFICE_APPLY";
  private static final EnumSet<OfficeMembershipStatus> OPEN_MEMBERSHIPS =
      EnumSet.of(
          OfficeMembershipStatus.PENDING,
          OfficeMembershipStatus.APPROVED,
          OfficeMembershipStatus.SUSPENDED);

  public record Status(
      long id,
      String status,
      Long officeId,
      String officeName,
      Instant expiresAt,
      boolean internalTest) {}

  public record StaffAssignment(long officeId, String officeName, boolean internalTest) {}

  public record ReviewItem(Status application, long applicantUserId, Long staffUserId) {}

  private final InternalTestOfficeApplicationRepository applications;
  private final AppUserRepository users;
  private final OfficeRepository offices;
  private final OfficeRegistrationRepository registrations;
  private final SubscriptionRepository subscriptions;
  private final OfficeMembershipRepository memberships;
  private final OfficeMembershipHistoryRepository history;
  private final MemberSessionRefreshService sessions;
  private final LegalNoticeService notices;
  private final OpsAuditLogRepository audit;
  private final AdvisoryLock lock;
  private final Clock clock;

  public InternalTestOfficeApplicationService(
      InternalTestOfficeApplicationRepository applications,
      AppUserRepository users,
      OfficeRepository offices,
      OfficeRegistrationRepository registrations,
      OfficeMembershipRepository memberships,
      OfficeMembershipHistoryRepository history,
      MemberSessionRefreshService sessions,
      LegalNoticeService notices,
      OpsAuditLogRepository audit,
      AdvisoryLock lock,
      Clock clock,
      SubscriptionRepository subscriptions) {
    this.applications = applications;
    this.users = users;
    this.offices = offices;
    this.registrations = registrations;
    this.memberships = memberships;
    this.history = history;
    this.sessions = sessions;
    this.notices = notices;
    this.audit = audit;
    this.lock = lock;
    this.clock = clock;
    this.subscriptions = subscriptions;
  }

  @Transactional
  public Status invite(long operatorId, long applicantId, Long staffId, String officeName) {
    if (Objects.equals(applicantId, staffId)) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    var existing = applications.findForApplicant(applicantId, false);
    if (existing.isPresent()) {
      return retryInvitation(existing.get(), staffId, officeName);
    }
    requireAvailableAccount(applicantId);
    requireOptionalStaff(staffId);
    Instant now = clock.instant();
    var created =
        applications.insertInvitation(
            operatorId, applicantId, staffId, officeName, now, now.plus(INVITATION_VALIDITY));
    if (created.isEmpty()) {
      return retryInvitation(
          applications
              .findForApplicant(applicantId, false)
              .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION)),
          staffId,
          officeName);
    }
    audit.insert(
        operatorId, "INTERNAL_TEST_OFFICE_INVITED", AUDIT_TARGET, created.get(), null, now);
    return status(applications.findForApplicant(applicantId, false).orElseThrow());
  }

  @Transactional(readOnly = true)
  public Status get(long userId) {
    return status(
        applications
            .findForApplicant(userId, false)
            .orElseThrow(InternalTestOfficeApplicationService::notFound));
  }

  @Transactional
  public Status submit(long userId, LegalNoticeConfirmationInput confirmation) {
    lockAccountFlows(userId);
    Application application =
        applications
            .findForApplicant(userId, true)
            .orElseThrow(InternalTestOfficeApplicationService::notFound);
    if (application.submittedAt() != null) {
      return status(application);
    }
    Instant now = clock.instant();
    if (!now.isBefore(application.expiresAt())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    requireAvailableAccount(userId);
    notices.record(
        userId, notices.requireMatch(LegalNoticeRoute.OFFICE_REGISTER, confirmation), null);
    applications.submit(application.id(), now);
    return status(applications.findForApplicant(userId, false).orElseThrow());
  }

  @Transactional(readOnly = true)
  public List<ReviewItem> pending() {
    return applications.pending().stream()
        .map(a -> new ReviewItem(status(a), a.applicantUserId(), a.staffUserId()))
        .toList();
  }

  @Transactional(readOnly = true)
  public StaffAssignment staffAssignment(long userId) {
    Application application =
        applications
            .findStaffAssignment(userId)
            .orElseThrow(InternalTestOfficeApplicationService::notFound);
    return new StaffAssignment(application.officeId(), application.officeName(), true);
  }

  @Transactional
  public Status review(long operatorId, long id, boolean approve) {
    Application preliminary =
        applications.find(id, false).orElseThrow(InternalTestOfficeApplicationService::notFound);
    lockAccountFlows(preliminary.applicantUserId());
    Application application =
        applications.find(id, true).orElseThrow(InternalTestOfficeApplicationService::notFound);
    String decision = approve ? "APPROVED" : "REJECTED";
    if (decision.equals(application.decision())) {
      return status(application);
    }
    if (application.decision() != null || application.submittedAt() == null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant now = clock.instant();
    if (approve) {
      approve(application, operatorId, now);
    } else {
      applications.review(id, operatorId, decision, null, now);
    }
    audit.insert(operatorId, "INTERNAL_TEST_OFFICE_" + decision, AUDIT_TARGET, id, null, now);
    return status(applications.find(id, false).orElseThrow());
  }

  private void approve(Application application, long operatorId, Instant now) {
    long userId = application.applicantUserId();
    requireAvailableAccount(userId);
    requireOptionalStaff(application.staffUserId());
    long officeId =
        offices.saveAndFlush(Office.registerInternalTest(application.officeName())).getId();
    applications.review(application.id(), operatorId, "APPROVED", officeId, now);
    long membershipId =
        memberships
            .saveAndFlush(
                OfficeMembership.approve(
                    userId, officeId, OfficeMembershipRole.OWNER, OfficeRequestSource.REGISTRATION))
            .getId();
    history.insert(
        membershipId, null, OfficeMembershipStatus.APPROVED, Actor.SYSTEM, null, null, now);
    subscriptions.saveAndFlush(Subscription.startPrePayment(officeId, SubscriptionPlan.TEAM, now));
    applications.classify(officeId, operatorId);
    sessions.refreshAfterCommit(userId);
  }

  private void lockAccountFlows(long userId) {
    lock.lockForTransaction("office-registration:user:" + userId);
    lock.lockForTransaction("membership:user:" + userId);
  }

  private void requireAvailableAccount(long userId) {
    if (users
        .findById(userId)
        .filter(user -> user.getAccountStatus() == AccountStatus.ACTIVE)
        .isEmpty()) {
      throw notFound();
    }
    if (memberships.existsByUserIdAndStatusIn(userId, OPEN_MEMBERSHIPS)
        || registrations.existsByApplicantUserIdAndStatusIn(
            userId, RegistrationStatus.IN_PROGRESS)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  private void requireOptionalStaff(Long staffUserId) {
    if (staffUserId != null) {
      requireAvailableAccount(staffUserId);
    }
  }

  private Status retryInvitation(Application application, Long staffId, String name) {
    if (!Objects.equals(application.staffUserId(), staffId)
        || !application.officeName().equals(name)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return status(application);
  }

  private Status status(Application application) {
    String state = application.decision();
    if (state == null) {
      if (application.submittedAt() != null) {
        state = "PENDING_REVIEW";
      } else {
        state = clock.instant().isBefore(application.expiresAt()) ? "INVITED" : "EXPIRED";
      }
    }
    return new Status(
        application.id(),
        state,
        application.officeId(),
        application.officeName(),
        application.expiresAt(),
        true);
  }

  private static BusinessException notFound() {
    return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
  }
}
