package com.sairo.be.domain.auth.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

@Schema(description = "카카오 앱 로그인 코드 교환 요청")
public record AppSessionRequest(
    @Schema(description = "앱 복귀 주소로 받은 일회용 코드") @NotNull @Size(max = 200) String code,
    @Schema(description = "시작 때 보낸 codeChallenge의 원본 값(PKCE code_verifier)")
        @NotNull @Size(max = 200) String codeVerifier) {

  @Override
  public String toString() {
    return "AppSessionRequest[***]";
  }
}
