package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.office.entity.OfficeRegistration;
import com.sairo.be.domain.office.repository.OfficeRegistrationRepository;
import com.sairo.be.domain.ops.dto.request.OpsOnsiteRequests.DesignationProposeRequest;
import com.sairo.be.domain.ops.dto.request.OpsOnsiteRequests.DesignationRevokeRequest;
import com.sairo.be.domain.ops.dto.response.OpsOnsiteResponses;
import com.sairo.be.domain.ops.entity.OnsiteTypes.DesignationStatus;
import com.sairo.be.domain.ops.mapper.OpsOnsiteMapper;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository.DesignationRow;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.support.BusinessNumbers;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class OfficeOnsiteDesignationService {

  private static final String TARGET_TYPE = "OFFICE_ONSITE_DESIGNATION";

  private final OfficeRegistrationRepository registrationRepository;
  private final OfficeOnsiteRepository onsite;
  private final OperatorAccountRepository accounts;
  private final OpsAuditLogRepository auditLog;
  private final Clock clock;

  public OfficeOnsiteDesignationService(
      OfficeRegistrationRepository registrationRepository,
      OfficeOnsiteRepository onsite,
      OperatorAccountRepository accounts,
      OpsAuditLogRepository auditLog,
      Clock clock) {
    this.registrationRepository = registrationRepository;
    this.onsite = onsite;
    this.accounts = accounts;
    this.auditLog = auditLog;
    this.clock = clock;
  }

  @Transactional
  public OpsOnsiteResponses.Designation propose(
      long operatorId, DesignationProposeRequest request) {
    requireReviewer(operatorId);
    String authority = request.registrationAuthority().strip();
    String license = request.realEstateLicenseNumber().strip();
    String businessNumber =
        BusinessNumbers.normalize(request.businessRegistrationNumber())
            .orElseThrow(() -> invalid("businessRegistrationNumber", "사업자등록번호는 숫자 10자리여야 합니다."));
    String reason = request.reasonNote().strip();
    rejectSensitive("reasonNote", reason);
    OfficeRegistration registration =
        registrationRepository
            .findByIdForUpdate(request.registrationId())
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (!registration.acceptsOnsiteApproval()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (!authority.equals(registration.getRegistrationAuthority())
        || !license.equals(registration.getRealEstateLicenseNumber())
        || !businessNumber.equals(registration.getBusinessRegistrationNumber())) {
      throw invalid("registrationId", "지정 대상의 등록관청·개설등록번호·사업자등록번호가 신청서와 같아야 합니다.");
    }
    if (onsite.officeExists(license, businessNumber)) {
      throw new BusinessException(ErrorCode.OFFICE_ALREADY_EXISTS);
    }
    Instant now = clock.instant();
    for (long expiredId : onsite.revokeExpiredDesignations(authority, license, operatorId, now)) {
      auditLog.insert(
          operatorId, "OFFICE_ONSITE_DESIGNATION_REVOKED", TARGET_TYPE, expiredId, "expired", now);
    }
    long id =
        onsite
            .insertDesignation(
                registration.getId(), authority, license, businessNumber, reason, operatorId, now)
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    auditLog.insert(operatorId, "OFFICE_ONSITE_DESIGNATION_PROPOSED", TARGET_TYPE, id, null, now);
    return OpsOnsiteMapper.toDesignation(onsite.findDesignation(id).orElseThrow());
  }

  @Transactional
  public OpsOnsiteResponses.Designation approve(long operatorId, long designationId) {
    requireReviewer(operatorId);
    DesignationRow designation = lock(designationId);
    if (designation.status() != DesignationStatus.PROPOSED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (designation.proposedByOperatorId() == operatorId) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
    if (!accounts.isActiveWithRole(designation.proposedByOperatorId(), OperatorRole.REVIEW)) {
      throw new BusinessException(ErrorCode.APPROVAL_INVALIDATED);
    }
    Instant now = clock.instant();
    onsite.approveDesignation(
        designationId, operatorId, now, now.plus(OnsiteApprovalRules.DESIGNATION_VALIDITY));
    auditLog.insert(
        operatorId, "OFFICE_ONSITE_DESIGNATION_APPROVED", TARGET_TYPE, designationId, null, now);
    return OpsOnsiteMapper.toDesignation(onsite.findDesignation(designationId).orElseThrow());
  }

  @Transactional
  public OpsOnsiteResponses.Designation revoke(
      long operatorId, long designationId, DesignationRevokeRequest request) {
    requireReviewer(operatorId);
    String reason = request.reason().strip();
    rejectSensitive("reason", reason);
    DesignationRow designation = lock(designationId);
    if (designation.status() != DesignationStatus.PROPOSED
        && designation.status() != DesignationStatus.APPROVED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant now = clock.instant();
    onsite.revokeDesignation(designationId, operatorId, reason, now);
    auditLog.insert(
        operatorId, "OFFICE_ONSITE_DESIGNATION_REVOKED", TARGET_TYPE, designationId, null, now);
    return OpsOnsiteMapper.toDesignation(onsite.findDesignation(designationId).orElseThrow());
  }

  @Transactional(readOnly = true)
  public PageResponse<OpsOnsiteResponses.Designation> list(String status, PageQuery pageQuery) {
    String filter = parseStatus(status);
    List<OpsOnsiteResponses.Designation> items =
        onsite
            .listDesignations(filter, pageQuery.size(), pageQuery.page() * pageQuery.size())
            .stream()
            .map(OpsOnsiteMapper::toDesignation)
            .toList();
    return PageResponse.of(
        items, pageQuery.page(), pageQuery.size(), onsite.countDesignations(filter));
  }

  private String parseStatus(String status) {
    if (status == null || status.isBlank()) {
      return null;
    }
    try {
      return DesignationStatus.valueOf(status.strip()).name();
    } catch (IllegalArgumentException e) {
      throw invalid("status", "지원하지 않는 상태입니다.");
    }
  }

  private void requireReviewer(long operatorId) {
    if (!accounts.isActiveWithRole(operatorId, OperatorRole.REVIEW)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private DesignationRow lock(long designationId) {
    return onsite
        .lockDesignation(designationId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private static void rejectSensitive(String field, String text) {
    if (OnsiteApprovalRules.leaksSensitiveData(text)) {
      throw BusinessException.withFieldErrors(
          ErrorCode.INVALID_REQUEST,
          List.of(
              new FieldErrorItem(
                  field, FieldErrorCode.NOT_ALLOWED, "주민등록번호나 계좌번호처럼 보이는 숫자는 적을 수 없습니다.")));
    }
  }

  private static BusinessException invalid(String field, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST,
        List.of(new FieldErrorItem(field, FieldErrorCode.INVALID_VALUE, message)));
  }
}
