package com.sairo.be.domain.auth.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "인증 메일·문자 발송 접수 응답")
public record VerificationSendResponse(
    @Schema(description = "발송 접수") boolean accepted,
    @Schema(description = "재발송 대기 초", example = "60") int resendAfterSeconds,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "이메일 인증 상태 조회에 쓰는 값. 상태를 조회할 수 없으면 없다", nullable = true)
        String statusTicket) {

  public VerificationSendResponse(boolean accepted, int resendAfterSeconds) {
    this(accepted, resendAfterSeconds, null);
  }
}
