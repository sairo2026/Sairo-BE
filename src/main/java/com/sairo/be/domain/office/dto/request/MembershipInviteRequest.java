package com.sairo.be.domain.office.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "구성원 초대 요청")
public record MembershipInviteRequest(
    @Schema(description = "사이로에 가입된 계정의 이메일") @NotBlank @Email @Size(max = 254) String email,
    @Schema(
            description = "하위 호환용. 생략하거나 STAFF, AGENT, DEPUTY 중 무엇을 보내도 직원으로 초대한다.",
            allowableValues = {"STAFF", "AGENT", "DEPUTY"},
            nullable = true)
        String role) {}
