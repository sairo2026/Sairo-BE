package com.sairo.be.domain.office.dto.request;

import com.sairo.be.domain.office.entity.MemberLegalIdentity;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;

@Schema(description = "구성원의 법적 신분 기록 요청")
public record MembershipLegalIdentityRequest(
    @Schema(
            description =
                "대표가 확인한 법적 신분. ASSISTANT는 중개보조원(역할이 DEPUTY일 때만), NOT_ASSISTANT는 중개보조원 아님(역할이 AGENT일 때만), UNCONFIRMED는 아직 확인하지 못함(어느 역할이든 가능)")
        @NotNull MemberLegalIdentity legalIdentity,
    @Schema(description = "대표가 법적 신분을 직접 확인했으면 true. 서비스는 법적 자격을 인증하지 않으며 대표의 확인 기록만 남긴다.") @NotNull Boolean ownerConfirmed) {}
