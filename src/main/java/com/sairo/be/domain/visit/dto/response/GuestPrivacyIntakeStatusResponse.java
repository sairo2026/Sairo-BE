package com.sairo.be.domain.visit.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "접수 확인 코드로 조회한 권리 요청 처리 상태. 사무소별 접수마다 코드가 따로 있다")
public record GuestPrivacyIntakeStatusResponse(
    String requestType,
    @Schema(description = "RECEIVED 접수, CONVERTED 정식 요청 처리 중, CLOSED 접수 또는 정식 요청 종결") String status,
    @Schema(description = "PENDING 본인 확인 전, VERIFIED, FAILED. 열람·삭제 처리는 본인 확인 뒤에만 한다")
        String verificationStatus,
    String officeName,
    OffsetDateTime receivedAt,
    OffsetDateTime resultDueAt,
    @Schema(nullable = true) OffsetDateTime closedAt,
    @Schema(nullable = true, description = "공개 처리 상태 화면에 게시된 지연 또는 10일 안내") String followupCode) {}
