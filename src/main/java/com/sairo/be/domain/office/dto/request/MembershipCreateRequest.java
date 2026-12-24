package com.sairo.be.domain.office.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "참여 요청과 초대 수락, 재신청 입력. 일반 직원은 본문이 비어 있어도 된다")
public record MembershipCreateRequest(
    @Schema(
            description =
                "생략하거나 STAFF이면 직원 역할로 요청한다. 자격증 번호는 선택이며 입력해도 서버가 자격을 확인했다고 보지 않는다. 기존 AGENT와 DEPUTY 값은 이전처럼 받는다.",
            allowableValues = {"STAFF", "AGENT", "DEPUTY"},
            nullable = true)
        String role,
    @Schema(description = "자격증 번호(선택, 확인된 값으로 취급하지 않는다)") String qualificationNumber,
    @Schema(description = "고용신고 확인(선택)") Boolean employmentReportConfirmed,
    @Schema(description = "교육 이수 확인(선택)") Boolean trainingConfirmed) {}
