package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.office.entity.OfficeRegistration;
import com.sairo.be.domain.office.repository.OfficeRegistrationRepository;
import com.sairo.be.domain.ops.dto.request.OpsOnsiteRequests.ApproveRequest;
import com.sairo.be.domain.ops.dto.request.OpsOnsiteRequests.CheckRequest;
import com.sairo.be.domain.ops.dto.response.OpsOnsiteResponses;
import com.sairo.be.domain.ops.dto.response.OpsRegistrationResponse;
import com.sairo.be.domain.ops.entity.OnsiteTypes;
import com.sairo.be.domain.ops.mapper.OpsOnsiteMapper;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository.ApplicantRow;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository.CheckRow;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository.DesignationRow;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.domain.ops.service.OnsiteApprovalRules.Facts;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.security.OperatorRole;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class OfficeOnsiteApprovalService {

  private static final String TARGET_TYPE = "OFFICE_REGISTRATION";
  private static final String HISTORY_REASON = "현장 확인 승인(ONSITE_VISIT)";

  private final OfficeRegistrationRepository registrationRepository;
  private final OfficeOnsiteRepository onsite;
  private final OperatorAccountRepository accounts;
  private final OpsAuditLogRepository auditLog;
  private final OperatorRegistrationReviewService reviewService;
  private final Clock clock;

  public OfficeOnsiteApprovalService(
      OfficeRegistrationRepository registrationRepository,
      OfficeOnsiteRepository onsite,
      OperatorAccountRepository accounts,
      OpsAuditLogRepository auditLog,
      OperatorRegistrationReviewService reviewService,
      Clock clock) {
    this.registrationRepository = registrationRepository;
    this.onsite = onsite;
    this.accounts = accounts;
    this.auditLog = auditLog;
    this.reviewService = reviewService;
    this.clock = clock;
  }

  @Transactional
  public OpsOnsiteResponses.Check recordCheck(
      long operatorId, Long registrationId, CheckRequest request) {
    requireReviewer(operatorId);
    OfficeRegistration registration = lock(registrationId);
    if (!registration.acceptsOnsiteApproval() || onsite.hasSwitchedToEvidence(registrationId)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    ApplicantRow applicant = onsite.lockApplicant(registration.getApplicantUserId());
    Facts facts = OnsiteApprovalRules.facts(registration, applicant);
    DesignationRow designation =
        onsite
            .lockOpenDesignation(registrationId)
            .orElseThrow(() -> new BusinessException(ErrorCode.FORBIDDEN));
    Instant now = clock.instant();
    if (!designation.usableAt(now) || !OnsiteApprovalRules.designationMatches(designation, facts)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }

    List<FieldErrorItem> errors = new ArrayList<>(OnsiteApprovalRules.textViolations(request));
    Instant checkedAt = request.officialCheckedAt().toInstant();
    if (checkedAt.isAfter(now.plus(OnsiteApprovalRules.CLOCK_SKEW))) {
      errors.add(
          new FieldErrorItem(
              "officialCheckedAt", FieldErrorCode.OUT_OF_RANGE, "공식 자료 확인 시각이 미래일 수 없습니다."));
    }
    if (request.decision() == OnsiteTypes.Decision.PROCEED) {
      if (!applicant.active()) {
        throw new BusinessException(ErrorCode.INVALID_TRANSITION);
      }
      errors.addAll(OnsiteApprovalRules.proceedViolations(request, facts, now));
    }
    if (!errors.isEmpty()) {
      throw BusinessException.withFieldErrors(ErrorCode.INVALID_REQUEST, errors);
    }

    OnsiteTypes.Outcome outcome =
        switch (request.decision()) {
          case PROCEED -> OnsiteTypes.Outcome.READY;
          case HOLD -> OnsiteTypes.Outcome.ON_HOLD;
          case SWITCH_TO_EVIDENCE -> OnsiteTypes.Outcome.SWITCHED_TO_EVIDENCE;
        };
    long checkId =
        onsite.insertCheck(
            new OfficeOnsiteRepository.NewCheck(
                registrationId,
                designation.id(),
                registration.getApplicantUserId(),
                operatorId,
                now,
                outcome,
                request.officialSourceType(),
                request.officialLookupResult(),
                checkedAt,
                request.businessStatus(),
                request.checks().licenseNumberVerified(),
                request.checks().businessStatusVerified(),
                request.checks().representativeAuthorityVerified(),
                request.checks().identityVerified(),
                request.officialSourceNote().strip(),
                request.fieldCheckNote().strip(),
                blankToNull(request.memo()),
                OnsiteApprovalRules.factsDigest(facts)));
    auditLog.insert(
        operatorId,
        "OFFICE_REGISTRATION_ONSITE_CHECK_RECORDED",
        TARGET_TYPE,
        registrationId,
        "checkId="
            + checkId
            + ", outcome="
            + outcome.name()
            + ", designationId="
            + designation.id(),
        now);
    return OpsOnsiteMapper.toCheck(onsite.findCheck(checkId).orElseThrow());
  }

  @Transactional
  public OpsRegistrationResponse approveOnsite(
      long operatorId, Long registrationId, ApproveRequest request) {
    requireReviewer(operatorId);
    OfficeRegistration registration = lock(registrationId);
    if (!registration.acceptsOnsiteApproval()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    List<FieldErrorItem> errors = new ArrayList<>(approvalCheckErrors(request));
    errors.addAll(OnsiteApprovalRules.textViolations(request.officialSourceNote(), request.memo()));
    if (!errors.isEmpty()) {
      throw BusinessException.withFieldErrors(ErrorCode.INVALID_REQUEST, errors);
    }
    CheckRow check =
        onsite
            .latestCheck(registrationId)
            .filter(c -> c.id() == request.onsiteCheckId())
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    if (check.outcome() != OnsiteTypes.Outcome.READY) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (check.recordedByOperatorId() == operatorId) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
    if (!accounts.isActiveWithRole(check.recordedByOperatorId(), OperatorRole.REVIEW)) {
      throw new BusinessException(ErrorCode.APPROVAL_INVALIDATED);
    }
    ApplicantRow applicant = onsite.lockApplicant(registration.getApplicantUserId());
    DesignationRow designation =
        onsite
            .lockOpenDesignation(registrationId)
            .orElseThrow(() -> new BusinessException(ErrorCode.FORBIDDEN));
    Instant now = clock.instant();
    if (!OnsiteApprovalRules.approvalWindowOpen(check.recordedAt(), now)) {
      throw new BusinessException(ErrorCode.APPROVAL_INVALIDATED);
    }
    if (!applicant.active()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Facts facts = OnsiteApprovalRules.facts(registration, applicant);
    if (!designation.usableAt(now) || !OnsiteApprovalRules.designationMatches(designation, facts)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    if (designation.id() != check.designationId()) {
      throw new BusinessException(ErrorCode.APPROVAL_INVALIDATED);
    }
    if (!OnsiteApprovalRules.factsDigest(facts).equals(check.factsDigest())) {
      throw new BusinessException(ErrorCode.APPROVAL_INVALIDATED);
    }

    OpsRegistrationResponse response =
        reviewService.finalizeApproval(
            new OperatorRegistrationReviewService.Approval(
                operatorId,
                registration,
                registration.getStatus(),
                HISTORY_REASON,
                "OFFICE_REGISTRATION_ONSITE_APPROVED",
                "checkId="
                    + check.id()
                    + ", recordedBy="
                    + check.recordedByOperatorId()
                    + ", designationId="
                    + designation.id()
                    + ", basis=ONSITE_VISIT",
                true,
                now,
                registration.getCreatedAt()));
    onsite.insertApproval(
        new OfficeOnsiteRepository.NewApproval(
            registrationId,
            check.id(),
            designation.id(),
            registration.getResultingOfficeId(),
            check.recordedByOperatorId(),
            operatorId,
            now,
            request.officialSourceNote().strip(),
            blankToNull(request.memo())));
    onsite.consumeDesignation(designation.id(), registrationId, now);
    return response;
  }

  private static List<FieldErrorItem> approvalCheckErrors(ApproveRequest request) {
    List<FieldErrorItem> errors = new ArrayList<>();
    if (!request.checks().licenseNumberVerified()) {
      errors.add(notVerified("checks.licenseNumberVerified"));
    }
    if (!request.checks().businessStatusVerified()) {
      errors.add(notVerified("checks.businessStatusVerified"));
    }
    if (!request.checks().representativeAuthorityVerified()) {
      errors.add(notVerified("checks.representativeAuthorityVerified"));
    }
    if (!request.checks().identityVerified()) {
      errors.add(notVerified("checks.identityVerified"));
    }
    return errors;
  }

  private static FieldErrorItem notVerified(String field) {
    return new FieldErrorItem(field, FieldErrorCode.INVALID_VALUE, "승인자가 직접 확인한 항목이어야 합니다.");
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.strip();
  }

  private void requireReviewer(long operatorId) {
    if (!accounts.isActiveWithRole(operatorId, OperatorRole.REVIEW)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private OfficeRegistration lock(Long registrationId) {
    return registrationRepository
        .findByIdForUpdate(registrationId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }
}
