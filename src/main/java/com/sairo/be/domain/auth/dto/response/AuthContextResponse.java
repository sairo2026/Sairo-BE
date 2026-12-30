package com.sairo.be.domain.auth.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "접근 상태 8조건 판정 결과")
public record AuthContextResponse(
    @Schema(description = "지금 로그인한 본인의 사용자 번호. GET /api/me의 userId와 같은 값", example = "1")
        Long userId,
    @Schema(description = "접근 상태 판정 결과") String accessCondition,
    @Schema(description = "승인된 소속의 사무소 ID") Long officeId,
    @Schema(description = "승인된 소속의 사무소 이름", nullable = true) String officeName,
    @Schema(description = "승인된 소속의 역할") String role,
    @Schema(description = "고객에게 보이는 역할 묶음 OWNER(대표)/STAFF(직원)", nullable = true) String roleGroup,
    @Schema(description = "진행 중인 사무소 인증 신청 ID") Long pendingRegistrationId,
    @Schema(description = "진행 중인 사무소 참여 요청 ID") Long pendingMembershipId,
    @Schema(description = "미해결 참여거절·신규반려") UnresolvedRejectionResponse unresolvedRejection,
    @Schema(description = "미납 유예 종료 시각") OffsetDateTime graceUntil,
    @Schema(description = "반환 기간 종료 시각") OffsetDateTime returnPeriodEndsAt,
    @Schema(description = "인증 회수 또는 재인증 중단 구분") String restrictionReason,
    @Schema(description = "퇴사, 내보내짐, 접근 정지 구분") String removalReason,
    @Schema(description = "약관 개정 재동의가 필요한지") boolean reconsentRequired,
    @Schema(description = "다음 로그인 때 기존 이용자 변경 고지를 보여야 하는지. 계정당 한 번이며 확인을 기록하면 false가 된다")
        boolean legalNoticePending) {}
