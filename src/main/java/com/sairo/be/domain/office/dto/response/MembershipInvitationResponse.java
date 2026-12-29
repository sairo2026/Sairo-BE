package com.sairo.be.domain.office.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "초대 발급·재발송 결과")
public record MembershipInvitationResponse(
    @Schema(description = "초대 접수 응답에서는 항상 0이다. 취소에는 invitationId를 쓴다") Long membershipId,
    OffsetDateTime expiresAt,
    String status,
    String role,
    String roleGroup,
    Long officeId,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt,
    Long version,
    @Schema(description = "초대 접수 번호. 재발송 응답에는 없다", nullable = true)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        Long invitationId) {}
