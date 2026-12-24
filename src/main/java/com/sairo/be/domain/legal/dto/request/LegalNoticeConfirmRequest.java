package com.sairo.be.domain.legal.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "법적 고지 확인 기록 요청")
public record LegalNoticeConfirmRequest(
    @Schema(
            description =
                "경로 코드. 단독 확인은 기존 이용자 변경 고지(EXISTING_USER_NOTICE)만 받는다. 나머지 경로는 각 요청 본문의 legalNoticeConfirmation으로만 기록한다",
            allowableValues = {"EXISTING_USER_NOTICE"})
        @NotBlank @Size(max = 30) String routeCode,
    @Schema(description = "확인 항목 코드", example = "LN_ROLE_CHANGE_NOTICE") @NotBlank @Size(max = 40) String itemCode,
    @Schema(description = "확인한 문구 버전", example = "2026-12-24.v1") @NotBlank @Size(max = 30) String version,
    @Schema(description = "확인한 문구의 내용 해시(SHA-256 소문자 16진 64자)") @NotBlank @Size(max = 64) String contentHash) {}
