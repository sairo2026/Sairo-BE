package com.sairo.be.domain.auth.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "이메일 인증 완료 응답")
public record EmailVerifyResponse(
    @Schema(description = "이메일 인증 완료를 증명하는 서명된 티켓") String verifiedEmailTicket,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "가입 용도의 주소 소유 확인 이후 발견한 활성 계정 여부")
        Boolean existingAccountFound,
    @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(description = "이 링크로 방금 인증한 이메일 주소")
        String verifiedEmail) {}
