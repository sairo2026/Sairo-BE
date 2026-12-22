package com.sairo.be.domain.ops.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

public final class OpsOnsiteResponses {

  private OpsOnsiteResponses() {}

  @Schema(description = "현장 확인 대상 지정")
  public record Designation(
      Long designationId,
      Long registrationId,
      String registrationAuthority,
      String realEstateLicenseNumber,
      String businessRegistrationNumber,
      String basis,
      String reasonNote,
      String status,
      Long proposedByOperatorId,
      String proposedByName,
      OffsetDateTime proposedAt,
      Long approvedByOperatorId,
      String approvedByName,
      OffsetDateTime approvedAt,
      OffsetDateTime expiresAt,
      OffsetDateTime revokedAt,
      String revokeReason,
      Long consumedRegistrationId) {}

  @Schema(description = "현장 확인 기록. 공식 자료 확인은 운영자 수기이며 자동 조회가 아니다")
  public record Check(
      Long checkId,
      Long registrationId,
      Long designationId,
      String outcome,
      String basis,
      String officialSourceType,
      String officialLookupResult,
      OffsetDateTime officialCheckedAt,
      String businessStatus,
      boolean licenseNumberVerified,
      boolean businessStatusVerified,
      boolean representativeAuthorityVerified,
      boolean identityVerified,
      String officialSourceNote,
      String fieldCheckNote,
      String memo,
      Long recordedByOperatorId,
      String recordedByName,
      OffsetDateTime recordedAt) {}

  @Schema(description = "현장 확인 승인 결과. 승인 전에는 null")
  public record Approval(
      String basis,
      String result,
      Long verifiedBy,
      String verifiedByName,
      OffsetDateTime verifiedAt,
      Long checkId,
      Long recordedBy,
      String recordedByName,
      OffsetDateTime recordedAt,
      Long designationId) {}
}
