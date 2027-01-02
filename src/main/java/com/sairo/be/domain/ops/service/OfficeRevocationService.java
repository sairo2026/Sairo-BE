package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.RevokedOfficeSettlements.RevokedOffice;
import com.sairo.be.domain.billing.repository.RevokedOfficeSettlements.State;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.service.AuthSuspensionService;
import com.sairo.be.domain.billing.service.BillingNoticeDispatcher;
import com.sairo.be.domain.office.entity.OfficeRegistration;
import com.sairo.be.domain.office.entity.RegistrationActor;
import com.sairo.be.domain.office.entity.RegistrationStatus;
import com.sairo.be.domain.office.repository.OfficeRegistrationRecordRepository;
import com.sairo.be.domain.office.repository.OfficeRegistrationRepository;
import com.sairo.be.domain.ops.dto.request.OpsOfficeReapproveRequest;
import com.sairo.be.domain.ops.dto.request.OpsOfficeRevokeRequest;
import com.sairo.be.domain.ops.dto.response.OpsOfficeReapproveResponse;
import com.sairo.be.domain.ops.dto.response.OpsOfficeRevokeResponse;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@RequiredArgsConstructor
@Service
public class OfficeRevocationService {

  private final OperatorRegistrationReviewService reviewService;
  private final AuthSuspensionService authSuspensions;
  private final OfficeRegistrationRepository registrations;
  private final OfficeRegistrationRecordRepository records;
  private final SubscriptionRepository subscriptions;
  private final BillingQueryRepository billingQueries;
  private final BillingNoticeDispatcher noticeDispatcher;
  private final OpsAuditLogRepository auditLogs;
  private final Clock clock;

  public OpsOfficeRevokeResponse revoke(
      long operatorId, Long officeId, OpsOfficeRevokeRequest request) {
    OpsOfficeRevokeResponse response = reviewService.revokeOffice(operatorId, officeId, request);
    authSuspensions.settleRevokedOffice(officeId);
    return response;
  }

  @Transactional
  public OpsOfficeReapproveResponse reapprove(
      long operatorId, Long officeId, OpsOfficeReapproveRequest request) {
    if (!authSuspensions.settlementEnabled()) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    Optional<Long> subscriptionId = authSuspensions.lockSubscription(officeId);
    OfficeRegistration registration =
        registrations
            .findByResultingOfficeIdForUpdate(officeId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (registration.getStatus() != RegistrationStatus.REVOKED) {
      throw refused("NOT_REVOKED");
    }
    if (billingQueries.isOfficeClosed(officeId)) {
      throw refused("OFFICE_CLOSED");
    }
    reviewService.requireNoEvidenceDeletion(registration.getId());
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    boolean resumes = requireReady(officeId, now);
    registration.reapprove();
    registrations.saveAndFlush(registration);
    records.insertHistory(
        registration.getId(),
        RegistrationStatus.REVOKED,
        RegistrationStatus.APPROVED,
        RegistrationActor.OPERATOR,
        operatorId,
        request.reason().strip(),
        now);
    auditLogs.insert(operatorId, "OFFICE_REAPPROVED", "OFFICE", officeId, null, now);
    if (resumes) {
      authSuspensions.resume(officeId, now);
    } else {
      noticeDispatcher.authResumed(officeId, registration.getId());
    }
    return new OpsOfficeReapproveResponse(
        officeId,
        registration.getId(),
        registration.getStatus().name(),
        subscriptionId
            .flatMap(subscriptions::findById)
            .map(Subscription::getStatus)
            .map(Enum::name)
            .orElse(null),
        resumes);
  }

  private boolean requireReady(long officeId, Instant now) {
    Optional<RevokedOffice> found = billingQueries.revokedOffice(officeId);
    if (found.isEmpty()) {
      return false;
    }
    RevokedOffice revoked = found.get();
    if (revoked.state() == State.PAYMENT_UNCONFIRMED) {
      throw refused("PAYMENT_UNCONFIRMED");
    }
    if (revoked.settles()) {
      throw refused("SETTLEMENT_PENDING");
    }
    if (revoked.state() != State.SUSPENDED) {
      return false;
    }
    if (!now.isBefore(revoked.suspendedAt().plus(AuthSuspensionService.REAUTH_WINDOW))) {
      throw refused("RESUME_WINDOW_PASSED");
    }
    return true;
  }

  private static BusinessException refused(String reason) {
    return BusinessException.withDetails(ErrorCode.INVALID_TRANSITION, Map.of("reason", reason));
  }
}
