package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.entity.AccessCondition;
import java.time.Instant;

public record AccessJudgement(
    AccessCondition accessCondition,
    Long officeId,
    String role,
    Long pendingRegistrationId,
    Long pendingMembershipId,
    UnresolvedRejection unresolvedRejection,
    Instant graceUntil,
    Instant returnPeriodEndsAt,
    OverdueReason overdueReason,
    String restrictionReason,
    String removalReason) {

  AccessJudgement withOverdueReason(OverdueReason reason) {
    return new AccessJudgement(
        accessCondition,
        officeId,
        role,
        pendingRegistrationId,
        pendingMembershipId,
        unresolvedRejection,
        graceUntil,
        returnPeriodEndsAt,
        reason,
        restrictionReason,
        removalReason);
  }

  public enum OverdueReason {
    UNPAID,
    SUBSCRIPTION_ENDED
  }

  public record UnresolvedRejection(String type, String reason) {}
}
