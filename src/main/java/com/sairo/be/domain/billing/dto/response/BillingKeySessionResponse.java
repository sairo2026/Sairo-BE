package com.sairo.be.domain.billing.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "카드 등록창을 열기 전 발급한 사무소별 고객 키와 결제 라우팅이 정한 토스 공개 키")
public record BillingKeySessionResponse(
    String customerKey,
    OffsetDateTime expiresAt,
    @Schema(
            description =
                "서버 라우팅과 같은 환경의 토스 공개 키(test_ck_ 또는 live_ck_). 라우팅이나 공개 키가 없으면 null이다. 운영 LIVE 화면은"
                    + " 서버의 LIVE 공개 키가 없거나 형식이 다르면 등록창을 열지 않는다. TEST 배포에서는 기존 테스트 기본 키를 사용할 수 있다.",
            nullable = true)
        String clientKey) {}
