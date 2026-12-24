package com.sairo.be.domain.office.dto.request;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

@Schema(description = "구성원 역할 변경 요청")
public record MembershipRoleUpdateRequest(
    @Schema(description = "AGENT 또는 DEPUTY") @NotNull OfficeMembershipRole role,
    @Schema(
            description = "중개보조원으로 확인된 구성원을 직원(AGENT)으로 바꿀 때 필수. 서버는 형식만 확인하며 법적 자격을 인증하지 않는다.",
            nullable = true)
        @Size(max = 30) String qualificationNumber,
    @Schema(
            description = "중개보조원으로 확인된 구성원을 직원(AGENT)으로 바꿀 때 필수. 대표가 직접 확인했으면 true",
            nullable = true)
        Boolean ownerConfirmed) {}
