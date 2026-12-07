package com.sairo.be.domain.billing.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "카드 등록창을 열기 전 발급한 사무소별 고객 키와 결제 라우팅이 정한 토스 공개 키")
public record BillingKeySessionResponse(
    String customerKey,
    OffsetDateTime expiresAt,
    @Schema(
            description =
                "카드 등록창에 쓸 토스 공개 클라이언트 키(test_ck_ 또는 live_ck_). 서버 결제 환경과 같은 키이며, 없으면 null이라 프런트의 기본 키를 쓴다.",
            nullable = true)
        String clientKey) {}
