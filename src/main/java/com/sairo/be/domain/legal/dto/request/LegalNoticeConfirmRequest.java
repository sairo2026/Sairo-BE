package com.sairo.be.domain.legal.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "법적 고지 확인 기록 요청")
public record LegalNoticeConfirmRequest(
    @Schema(
            description = "경로 코드",
            allowableValues = {
              "SIGNUP",
              "OFFICE_REGISTER",
              "STAFF_REQUEST",
              "INVITE_ACCEPT",
              "STAFF_APPROVE",
              "EXISTING_USER_NOTICE"
            })
        @NotBlank @Size(max = 30) String routeCode,
    @Schema(description = "확인 항목 코드", example = "LN_STAFF_ACCOUNT_SCOPE") @NotBlank @Size(max = 40) String itemCode,
    @Schema(description = "확인한 문구 버전", example = "2026-12-24.v1") @NotBlank @Size(max = 30) String version,
    @Schema(description = "확인한 문구의 내용 해시(SHA-256 소문자 16진 64자)") @NotBlank @Size(max = 64) String contentHash,
    @Schema(
            description =
                "사무소와 묶이는 경로(STAFF_REQUEST, INVITE_ACCEPT, STAFF_APPROVE)에서 쓴다."
                    + " STAFF_APPROVE는 필수이고 본인이 승인된 대표인 사무소여야 한다. 그 밖의 경로에서는 보내지 않는다.",
            nullable = true)
        Long officeId) {}
