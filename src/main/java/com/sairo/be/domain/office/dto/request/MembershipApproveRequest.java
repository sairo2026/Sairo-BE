package com.sairo.be.domain.office.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "참여 요청 승인 선택 입력. 본문을 생략하면 신분을 새로 확인하지 않고 접수된 역할 그대로 승인한다.")
public record MembershipApproveRequest(
    @Schema(
            nullable = true,
            allowableValues = {"ASSISTANT"},
            description =
                "대표가 확인한 법적 신분. ASSISTANT면 중개보조원으로 승인해 5배 한도와 담당 범위 제한·사전 고지가 적용된다. 생략하면 신분을 새로 확인하지 않으며, 이미 중개보조원으로 접수된 요청은 그대로 중개보조원으로 승인한다.")
        String legalStatus) {}
