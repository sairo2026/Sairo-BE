package com.sairo.be.domain.auth.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "이메일 인증 상태")
public record EmailVerificationStatusResponse(
    @Schema(description = "PENDING 대기, VERIFIED 인증 완료, REPLACED 더 최근 링크 있음, EXPIRED 만료")
        String state,
    @Schema(description = "링크 만료 시각") OffsetDateTime expiresAt) {}
