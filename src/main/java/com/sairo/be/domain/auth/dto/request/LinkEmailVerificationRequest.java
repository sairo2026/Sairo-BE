package com.sairo.be.domain.auth.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "연결할 이메일의 인증 링크 발송 요청")
public record LinkEmailVerificationRequest(
    @Schema(description = "인증 링크를 받을 주소", example = "agent@example.com")
        @NotBlank @Email @Size(max = 254) String email,
    @Schema(description = "발송 단계에서는 쓰지 않는다. 합치기 동의는 연결 완료 요청에 보낸다", nullable = true)
        Boolean mergeUnusedAccount) {}
