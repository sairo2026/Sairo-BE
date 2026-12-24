package com.sairo.be.domain.office.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "구성원 초대 요청")
public record MembershipInviteRequest(
    @Schema(description = "사이로에 가입된 계정의 이메일") @NotBlank @Email @Size(max = 254) String email,
    @Schema(
            description =
                "생략하거나 STAFF이면 직원으로 초대한다. 수락할 때 자격증 번호 유무로 역할이 바뀌지 않는다. 기존 AGENT와 DEPUTY 값은 이전처럼 받는다.",
            allowableValues = {"STAFF", "AGENT", "DEPUTY"},
            nullable = true)
        String role) {}
