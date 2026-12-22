package com.sairo.be.domain.ops.mapper;

import com.sairo.be.domain.ops.dto.response.OpsOnsiteResponses;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository.ApprovalRow;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository.CheckRow;
import com.sairo.be.domain.ops.repository.OfficeOnsiteRepository.DesignationRow;
import com.sairo.be.global.support.TimeRules;
import java.time.Instant;
import java.time.OffsetDateTime;

public final class OpsOnsiteMapper {

  private OpsOnsiteMapper() {}

  public static OpsOnsiteResponses.Designation toDesignation(DesignationRow row) {
    return new OpsOnsiteResponses.Designation(
        row.id(),
        row.registrationId(),
        row.registrationAuthority(),
        row.realEstateLicenseNumber(),
        row.businessRegistrationNumber(),
        row.basis(),
        row.reasonNote(),
        row.status().name(),
        row.proposedByOperatorId(),
        row.proposedByName(),
        offset(row.proposedAt()),
        row.approvedByOperatorId(),
        row.approvedByName(),
        offset(row.approvedAt()),
        offset(row.expiresAt()),
        offset(row.revokedAt()),
        row.revokeReason(),
        row.consumedRegistrationId());
  }

  public static OpsOnsiteResponses.Check toCheck(CheckRow row) {
    return new OpsOnsiteResponses.Check(
        row.id(),
        row.registrationId(),
        row.designationId(),
        row.outcome().name(),
        row.basis(),
        row.officialSourceType(),
        row.officialLookupResult(),
        offset(row.officialCheckedAt()),
        row.businessStatus(),
        row.licenseNumberVerified(),
        row.businessStatusVerified(),
        row.representativeAuthorityVerified(),
        row.identityVerified(),
        row.officialSourceNote(),
        row.fieldCheckNote(),
        row.memo(),
        row.recordedByOperatorId(),
        row.recordedByName(),
        offset(row.recordedAt()));
  }

  public static OpsOnsiteResponses.Approval toApproval(ApprovalRow row) {
    return new OpsOnsiteResponses.Approval(
        row.basis(),
        row.result(),
        row.approvedByOperatorId(),
        row.approvedByName(),
        offset(row.approvedAt()),
        row.checkId(),
        row.recordedByOperatorId(),
        row.recordedByName(),
        offset(row.recordedAt()),
        row.designationId());
  }

  private static OffsetDateTime offset(Instant instant) {
    return instant == null ? null : TimeRules.toDisplayOffset(instant);
  }
}
