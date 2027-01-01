package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.entity.OfficeRequestSource;
import com.sairo.be.domain.office.repository.MembershipRecordRepository.Row;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.security.StaffPrincipal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

final class MembershipRules {

  static final Duration REQUEST_VALIDITY = Duration.ofDays(30);
  static final Duration INVITATION_VALIDITY = Duration.ofDays(7);

  private MembershipRules() {}

  static void requireApprovedOwner(StaffPrincipal principal, Row caller) {
    if (caller == null
        || caller.officeId() != principal.officeId()
        || caller.userId() != principal.userId()
        || caller.status() != OfficeMembershipStatus.APPROVED
        || caller.role() != OfficeMembershipRole.OWNER) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  static Instant expiresAt(Row row) {
    return row.requestSource() == OfficeRequestSource.INVITE
        ? row.invitationExpiresAt()
        : row.createdAt().plus(REQUEST_VALIDITY);
  }

  static boolean isExpiredPending(Row row, Instant now) {
    return row.status() == OfficeMembershipStatus.PENDING && !expiresAt(row).isAfter(now);
  }

  static void requireLivePending(Row row, Instant now) {
    if (row.status() != OfficeMembershipStatus.PENDING || isExpiredPending(row, now)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  static boolean awaitsAcceptance(Row row) {
    return row.requestSource() == OfficeRequestSource.INVITE
        && row.status() == OfficeMembershipStatus.PENDING
        && row.invitationAcceptedAt() == null;
  }

  static boolean isGenericStaff(String role) {
    return role == null || role.isBlank() || "STAFF".equals(role.strip());
  }

  static boolean hasQualificationNumber(String qualificationNumber) {
    return qualificationNumber != null && !qualificationNumber.isBlank();
  }

  static OfficeMembershipRole requestedRole(String role, String qualificationNumber) {
    if (isGenericStaff(role)) {
      return OfficeMembershipRole.AGENT;
    }
    return switch (role.strip()) {
      case "AGENT" -> OfficeMembershipRole.AGENT;
      case "DEPUTY" -> OfficeMembershipRole.DEPUTY;
      case "OWNER" -> throw invalid("role", FieldErrorCode.NOT_ALLOWED, "대표 역할은 선택할 수 없습니다.");
      default ->
          throw invalid("role", FieldErrorCode.INVALID_VALUE, "STAFF, AGENT, DEPUTY 중 하나여야 합니다.");
    };
  }

  static OfficeMembershipRole invitedRole(String role) {
    if (isGenericStaff(role)) {
      return OfficeMembershipRole.AGENT;
    }
    return requestedRole(role, null);
  }

  static void requireOptionalNumber(String qualificationNumber) {
    if (hasQualificationNumber(qualificationNumber)) {
      requireNumberFormat(qualificationNumber.strip());
    }
  }

  static void requireQualification(
      String requestedRole,
      OfficeMembershipRole role,
      String qualificationNumber,
      Boolean employmentReportConfirmed,
      Boolean trainingConfirmed) {
    if (isGenericStaff(requestedRole)) {
      requireOptionalNumber(qualificationNumber);
      return;
    }
    requireQualification(role, qualificationNumber, employmentReportConfirmed, trainingConfirmed);
  }

  static void requireQualification(
      OfficeMembershipRole role,
      String qualificationNumber,
      Boolean employmentReportConfirmed,
      Boolean trainingConfirmed) {
    if (!Boolean.TRUE.equals(employmentReportConfirmed)) {
      throw invalid("employmentReportConfirmed", FieldErrorCode.REQUIRED, "고용신고 확인이 필요합니다.");
    }
    if (!Boolean.TRUE.equals(trainingConfirmed)) {
      throw invalid("trainingConfirmed", FieldErrorCode.REQUIRED, "교육 이수 확인이 필요합니다.");
    }
    boolean hasNumber = qualificationNumber != null && !qualificationNumber.isBlank();
    if (role == OfficeMembershipRole.AGENT) {
      if (!hasNumber) {
        throw invalid("qualificationNumber", FieldErrorCode.REQUIRED, "자격증 번호가 필요합니다.");
      }
      requireNumberFormat(qualificationNumber.strip());
    } else if (hasNumber) {
      throw invalid("qualificationNumber", FieldErrorCode.NOT_ALLOWED, "중개보조원은 자격증 번호를 받지 않습니다.");
    }
  }

  static String requirePromotionNumber(String qualificationNumber, Boolean ownerConfirmed) {
    if (!Boolean.TRUE.equals(ownerConfirmed)) {
      throw invalid("ownerConfirmed", FieldErrorCode.REQUIRED, "자격을 직접 확인했다는 대표 확인이 필요합니다.");
    }
    if (qualificationNumber == null || qualificationNumber.isBlank()) {
      throw invalid("qualificationNumber", FieldErrorCode.REQUIRED, "자격증 번호가 필요합니다.");
    }
    String number = qualificationNumber.strip();
    requireNumberFormat(number);
    return number;
  }

  static void requireApprovableNumber(OfficeMembershipRole role, String qualificationNumber) {
    if (role == OfficeMembershipRole.AGENT && hasQualificationNumber(qualificationNumber)) {
      requireNumberFormat(qualificationNumber.strip());
    }
  }

  private static void requireNumberFormat(String number) {
    if (number.length() > 30) {
      throw invalid("qualificationNumber", FieldErrorCode.TOO_LONG, "30자 이하로 입력해야 합니다.");
    }
    if (!number.matches("[0-9A-Za-z가-힣][0-9A-Za-z가-힣\\-./ ]*")) {
      throw invalid(
          "qualificationNumber", FieldErrorCode.INVALID_VALUE, "자격증 번호는 글자·숫자·하이픈으로 입력해야 합니다.");
    }
  }

  static String storedNumber(
      String requestedRole, OfficeMembershipRole role, String qualificationNumber) {
    if (isGenericStaff(requestedRole)) {
      return hasQualificationNumber(qualificationNumber) ? qualificationNumber.strip() : null;
    }
    return normalizedNumber(role, qualificationNumber);
  }

  static String normalizedNumber(OfficeMembershipRole role, String qualificationNumber) {
    return role == OfficeMembershipRole.AGENT && hasQualificationNumber(qualificationNumber)
        ? qualificationNumber.strip()
        : null;
  }

  static BusinessException invalid(String field, FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem(field, code, message)));
  }
}
