package com.sairo.be.domain.office.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "참여 요청과 초대 수락, 재신청 입력")
public record MembershipCreateRequest(
    @Schema(
            description = "하위 호환용. 직원은 모두 같은 역할이라 생략하거나 STAFF, AGENT, DEPUTY 중 무엇을 보내도 직원으로 처리한다.",
            allowableValues = {"STAFF", "AGENT", "DEPUTY"},
            nullable = true)
        String role,
    @Schema(description = "하위 호환용. 받아도 사용하지 않는다.") String qualificationNumber,
    @Schema(description = "하위 호환용. 받아도 사용하지 않는다.") Boolean employmentReportConfirmed,
    @Schema(description = "하위 호환용. 받아도 사용하지 않는다.") Boolean trainingConfirmed) {}
