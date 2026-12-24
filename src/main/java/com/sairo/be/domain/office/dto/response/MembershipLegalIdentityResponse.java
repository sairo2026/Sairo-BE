package com.sairo.be.domain.office.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "구성원의 법적 신분 기록 결과")
public record MembershipLegalIdentityResponse(
    Long membershipId,
    Long officeId,
    String role,
    String roleGroup,
    @Schema(description = "ASSISTANT, NOT_ASSISTANT, UNCONFIRMED 중 하나") String legalIdentity,
    OffsetDateTime legalIdentityConfirmedAt,
    @Schema(description = "직원의 법적 신분이 미기록이거나 아직 확인하지 못함이면 true")
        boolean legalIdentityNeedsConfirmation,
    OffsetDateTime updatedAt,
    Long version) {}
