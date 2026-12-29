package com.sairo.be.domain.auth.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "연결할 이메일의 인증 링크 발송 요청")
public record LinkEmailVerificationRequest(
    @Schema(description = "인증 링크를 받을 주소", example = "agent@example.com")
        @NotBlank
        @Email
        @Size(max = 254)
        String email,
    @Schema(description = "그 이메일로 만든 사용하지 않은 계정을 닫고 합치는 데 동의하면 true", nullable = true)
        Boolean mergeUnusedAccount) {}
