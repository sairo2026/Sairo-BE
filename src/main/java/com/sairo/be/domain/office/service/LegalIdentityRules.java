package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.entity.MemberLegalIdentity;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;

final class LegalIdentityRules {

  private LegalIdentityRules() {}

  static MemberLegalIdentity parseApprovalStatus(String legalStatus) {
    if (legalStatus == null) {
      return null;
    }
    for (MemberLegalIdentity identity : MemberLegalIdentity.values()) {
      if (identity.name().equals(legalStatus)) {
        return identity;
      }
    }
    throw MembershipRules.invalid(
        "legalStatus",
        FieldErrorCode.NOT_ALLOWED,
        "legalStatus는 ASSISTANT, NOT_ASSISTANT, UNCONFIRMED 중 하나여야 합니다.");
  }

  static void requireApprovalRoleMatch(MemberLegalIdentity identity, OfficeMembershipRole role) {
    if (identity == MemberLegalIdentity.NOT_ASSISTANT && role == OfficeMembershipRole.DEPUTY) {
      throw new BusinessException(ErrorCode.LEGAL_IDENTITY_ROLE_MISMATCH);
    }
  }

  static void requireRecordable(MemberLegalIdentity identity, OfficeMembershipRole role) {
    if (role == OfficeMembershipRole.OWNER) {
      throw MembershipRules.invalid(
          "membershipId", FieldErrorCode.NOT_ALLOWED, "대표의 법적 신분은 기록하지 않습니다.");
    }
    boolean matches =
        switch (identity) {
          case ASSISTANT -> role == OfficeMembershipRole.DEPUTY;
          case NOT_ASSISTANT -> role == OfficeMembershipRole.AGENT;
          case UNCONFIRMED -> true;
        };
    if (!matches) {
      throw new BusinessException(ErrorCode.LEGAL_IDENTITY_ROLE_MISMATCH);
    }
  }

  static void requireOwnerConfirmed(Boolean ownerConfirmed) {
    if (!Boolean.TRUE.equals(ownerConfirmed)) {
      throw MembershipRules.invalid(
          "ownerConfirmed", FieldErrorCode.REQUIRED, "법적 신분을 직접 확인했다는 대표 확인이 필요합니다.");
    }
  }

  static boolean needsConfirmation(String status, String role, String legalIdentity) {
    return "APPROVED".equals(status)
        && !"OWNER".equals(role)
        && (legalIdentity == null || MemberLegalIdentity.UNCONFIRMED.name().equals(legalIdentity));
  }
}
