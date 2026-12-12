package com.sairo.be.domain.support.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "도입 문의 접수 때 보여 줄 개인정보 안내. FE는 서버가 준 본문만 표시한다")
public record EnterpriseLeadNoticeResponse(
    @Schema(description = "안내 키") String noticeKey,
    @Schema(description = "안내 버전. 접수 요청의 acknowledgedNoticeVersion에 그대로 보낸다") String version,
    @Schema(description = "INTERNAL_CONFIRMED는 내부 확정이며 외부 법률 검토 완료가 아니다") String status,
    @Schema(description = "표시할 본문") String text,
    @Schema(description = "본문 SHA-256(NFC·LF·앞뒤 공백 제거). 접수 요청의 acknowledgedNoticeHash에 그대로 보낸다")
        String sha256,
    @Schema(description = "접수 창구가 열려 있는지. false면 접수 요청은 403 FEATURE_NOT_OPEN")
        boolean intakeOpen) {}
