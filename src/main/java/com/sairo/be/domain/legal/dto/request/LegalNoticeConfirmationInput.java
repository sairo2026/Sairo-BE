package com.sairo.be.domain.legal.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "요청에 함께 보내는 법적 고지 확인. 카탈로그 조회로 받은 값을 그대로 돌려보낸다")
public record LegalNoticeConfirmationInput(
    @Schema(description = "확인 항목 코드", example = "LN_STAFF_ACCOUNT_SCOPE") @NotBlank @Size(max = 40) String itemCode,
    @Schema(description = "확인한 문구 버전", example = "2026-12-24.v1") @NotBlank @Size(max = 30) String version,
    @Schema(description = "확인한 문구의 내용 해시(SHA-256 소문자 16진 64자)") @NotBlank @Size(max = 64) String contentHash) {}
