package com.sairo.be.domain.auth.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;

@Schema(description = "이메일 인증 상태 조회 요청. 두 값 중 하나만 보낸다")
public record EmailVerificationStatusRequest(
    @Schema(description = "인증 메일 발송 응답에서 받은 값", nullable = true) @Size(max = 600)
        String statusTicket,
    @Schema(description = "메일 링크의 인증 토큰", nullable = true) @Size(max = 200) String token) {}
