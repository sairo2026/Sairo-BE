package com.sairo.be.domain.auth.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "앱 로그인 교환 결과")
public record AppSessionResponse(
    @Schema(description = "카카오 가입 추가정보까지 마쳤는지. false면 가입 추가정보 입력이 먼저 필요하다") boolean signupCompleted,
    @Schema(description = "접근 상태 판정") AccessConditionResponse access) {}
