package com.sairo.be.domain.billing.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "환불 처리 상태 응답")
public record RefundRequestStatusResponse(
    Long refundId,
    Long invoiceId,
    @Schema(
            description =
                "RECEIVED 접수, REVIEWING 검토 중, APPROVED 검토 승인(PG 취소 전), PROCESSING 취소 요청 중,"
                    + " VERIFYING 취소 결과 확인 중, COMPLETED PG 취소 완료, REJECTED 승인 거절, FAILED 처리 실패",
            allowableValues = {
              "RECEIVED",
              "REVIEWING",
              "APPROVED",
              "PROCESSING",
              "VERIFYING",
              "COMPLETED",
              "REJECTED",
              "FAILED"
            })
        String status,
    String reasonCode,
    Long entitlementAmount,
    long previousRefundAmount,
    long reservedAmount,
    Long refundAmount,
    String rejectionReason,
    String failureReason,
    Calculation calculation,
    @Schema(description = "신청 일시") OffsetDateTime createdAt) {

  public record Calculation(
      long originalApprovedAmount,
      @Schema(description = "청구 기간 전체 초. 청구 기간이 없는 일회성 청구서는 null", nullable = true)
          Long totalPeriodSeconds,
      Long remainingPeriodSeconds,
      long couponExcludedAmount,
      long priorCompensationAmount,
      OffsetDateTime effectiveEndAt) {}
}
