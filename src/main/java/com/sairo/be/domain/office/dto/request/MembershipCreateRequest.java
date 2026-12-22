package com.sairo.be.domain.office.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "참여 요청과 초대 수락, 재신청의 자격 확인 입력")
public record MembershipCreateRequest(
    @Schema(
            description =
                "생략하거나 STAFF이면 자격증 번호가 있을 때 AGENT, 없을 때 DEPUTY로 서버가 정한다. 기존 AGENT와 DEPUTY도 받는다.",
            allowableValues = {"STAFF", "AGENT", "DEPUTY"},
            nullable = true)
        String role,
    @Schema(description = "자격증 번호(공인중개사 자격이 있을 때만)") String qualificationNumber,
    @Schema(description = "고용신고 확인") Boolean employmentReportConfirmed,
    @Schema(description = "교육 이수 확인") Boolean trainingConfirmed) {}
