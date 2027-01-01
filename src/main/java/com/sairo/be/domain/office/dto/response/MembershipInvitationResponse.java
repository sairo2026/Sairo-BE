package com.sairo.be.domain.office.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "초대 발급·재발송 결과")
public record MembershipInvitationResponse(
    @Schema(description = "가입 여부를 드러내지 않는 초대가 켜져 있으면 항상 0이고 취소에는 invitationId를 쓴다")
        Long membershipId,
    OffsetDateTime expiresAt,
    String status,
    String role,
    String roleGroup,
    Long officeId,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt,
    Long version,
    @Schema(description = "초대 접수 번호. 가입 여부를 드러내지 않는 초대가 켜져 있을 때만 있다", nullable = true)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        Long invitationId) {}
