package com.sairo.be.domain.office.dto.request;

import com.sairo.be.domain.legal.dto.request.LegalNoticeConfirmationInput;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;

@Schema(description = "참여 요청 승인 선택 입력. 본문을 생략하면 신분을 새로 확인하지 않고 접수된 역할 그대로 승인한다.")
public record MembershipApproveRequest(
    @Schema(
            nullable = true,
            allowableValues = {"ASSISTANT", "NOT_ASSISTANT", "UNCONFIRMED"},
            description =
                "대표가 확인한 법적 신분. ASSISTANT면 중개보조원으로 승인해 5배 한도와 담당 범위 제한·사전 고지가 적용되고 법적 신분으로도 기록한다. NOT_ASSISTANT(중개보조원 아님)와 UNCONFIRMED(아직 확인하지 못함)는 접수된 역할 그대로 승인하며 법적 신분과 확인한 대표·시각만 기록한다. 이미 중개보조원으로 접수된 요청에 NOT_ASSISTANT를 보내면 409다. 생략하면 신분을 새로 확인하지 않고 법적 신분은 미기록으로 남으며, 이미 중개보조원으로 접수된 요청은 그대로 중개보조원으로 승인한다.")
        String legalStatus,
    @Schema(
            description =
                "법적 고지 확인(경로 STAFF_APPROVE). 이 대표 계정이 해당 사무소에서 처음 승인할 때만 필요하다. 생략하면 강제 설정이 꺼진 동안에는 기존처럼 처리하고 켜진 뒤에는 처음 승인일 때만 거부한다",
            nullable = true)
        @Valid LegalNoticeConfirmationInput legalNoticeConfirmation) {}
