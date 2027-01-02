package com.sairo.be.domain.ops.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "인증이 취소된 사무소의 재승인 결과")
public record OpsOfficeReapproveResponse(
    Long officeId,
    Long registrationId,
    String registrationStatus,
    @Schema(description = "재승인 뒤 구독 상태. 구독이 없으면 null") String subscriptionStatus,
    @Schema(description = "인증 중단으로 멈춘 구독을 이번에 재개했는지") boolean subscriptionResumed) {}
