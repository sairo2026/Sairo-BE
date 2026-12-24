package com.sairo.be.domain.office.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "구성원 목록 항목. 대표가 아니면 membershipId, displayName, role, status만 값이 있다.")
public record OfficeMembershipListItemResponse(
    Long membershipId,
    Long userId,
    String displayName,
    String role,
    String roleGroup,
    String status,
    OffsetDateTime approvedAt,
    String requestSource,
    OffsetDateTime expiresAt,
    OffsetDateTime invitationAcceptedAt,
    String qualificationNumber,
    Boolean employmentReportConfirmed,
    Boolean trainingConfirmed,
    Boolean billable,
    Long officeId,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt,
    Long version,
    @Schema(nullable = true, description = "대표가 확인해 기록한 법적 신분. 대표에게만 값이 있고 미기록이면 null")
        String legalIdentity,
    @Schema(nullable = true, description = "법적 신분을 기록한 시각. 대표에게만 값이 있고 미기록이면 null")
        OffsetDateTime legalIdentityConfirmedAt,
    @Schema(nullable = true, description = "승인된 직원의 법적 신분이 미기록이거나 아직 확인하지 못함이면 true. 대표가 아니면 null")
        Boolean legalIdentityNeedsConfirmation) {}
