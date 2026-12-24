package com.sairo.be.domain.office.dto.request;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

@Schema(description = "구성원 역할 변경 요청")
public record MembershipRoleUpdateRequest(
    @Schema(description = "하위 호환용. 직원은 모두 같은 역할이라 값과 관계없이 직원으로 처리한다.") @NotNull OfficeMembershipRole role,
    @Schema(description = "하위 호환용. 받아도 사용하지 않는다.", nullable = true) @Size(max = 30) String qualificationNumber,
    @Schema(description = "하위 호환용. 받아도 사용하지 않는다.", nullable = true) Boolean ownerConfirmed) {}
