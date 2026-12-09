package com.sairo.be.domain.billing.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "카드 등록창을 열기 전 발급한 사무소별 고객 키와 결제 라우팅이 정한 토스 공개 키")
public record BillingKeySessionResponse(
    String customerKey,
    OffsetDateTime expiresAt,
    @Schema(
            description =
                "서버 라우팅과 같은 환경의 토스 공개 키(test_ck_ 또는 live_ck_). LIVE 등록에는 서버가 반환한 LIVE 키가 필요하다."
                    + " TEST에서만 서버 키가 없을 때 프런트의 TEST 기본 키를 사용할 수 있다.",
            nullable = true)
        String clientKey) {}
