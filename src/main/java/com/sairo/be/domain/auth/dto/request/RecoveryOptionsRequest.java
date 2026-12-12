package com.sairo.be.domain.auth.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;

@Schema(description = "이메일 또는 휴대폰 인증 티켓 중 하나로 기존 계정 복구 안내를 요청한다.")
public record RecoveryOptionsRequest(
    @Size(max = 2048) String verifiedEmailTicket, @Size(max = 2048) String verifiedPhoneTicket) {}
