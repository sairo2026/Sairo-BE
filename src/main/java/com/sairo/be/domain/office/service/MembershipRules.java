package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.entity.OfficeRequestSource;
import com.sairo.be.domain.office.repository.MembershipRecordRepository.Row;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

final class MembershipRules {

  static final Duration REQUEST_VALIDITY = Duration.ofDays(30);
  static final Duration INVITATION_VALIDITY = Duration.ofDays(7);

  private MembershipRules() {}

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

  static boolean isGenericStaff(String role) {
    return role == null || role.isBlank() || "STAFF".equals(role.strip());
  }

  static OfficeMembershipRole requestedRole(String role) {
    if (isGenericStaff(role)) {
      return OfficeMembershipRole.AGENT;
    }
    return switch (role.strip()) {
      case "AGENT", "DEPUTY" -> OfficeMembershipRole.AGENT;
      case "OWNER" -> throw invalid("role", FieldErrorCode.NOT_ALLOWED, "대표 역할은 선택할 수 없습니다.");
      default -> throw invalid("role", FieldErrorCode.INVALID_VALUE, "역할은 직원으로 요청해야 합니다.");
    };
  }

  static OfficeMembershipRole invitedRole(String role) {
    return requestedRole(role);
  }

  static BusinessException invalid(String field, FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem(field, code, message)));
  }
}
