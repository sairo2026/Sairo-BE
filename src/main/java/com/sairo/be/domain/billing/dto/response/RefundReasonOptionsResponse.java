package com.sairo.be.domain.billing.dto.response;

import com.sairo.be.domain.billing.entity.RefundReasonCode;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "대표가 환불 신청에서 고를 수 있는 사유 분류")
public record RefundReasonOptionsResponse(List<Option> reasons) {

  public record Option(
      @Schema(description = "환불 신청 요청의 reasonCode 값") String code,
      @Schema(description = "화면에 보일 사유 이름") String label) {}

  public static RefundReasonOptionsResponse customerSelectable() {
    return new RefundReasonOptionsResponse(
        List.of(
            option(RefundReasonCode.WITHDRAWAL_REQUEST, "이용 취소·청약철회 요청"),
            option(RefundReasonCode.LEGAL_WITHDRAWAL, "법령에 따른 청약철회·환불"),
            option(RefundReasonCode.FIRST_PAYMENT_FULL_REFUND, "첫 결제 전액 환불"),
            option(RefundReasonCode.DUPLICATE_CHARGE, "중복 청구"),
            option(RefundReasonCode.INCORRECT_CHARGE, "잘못된 청구"),
            option(RefundReasonCode.SERVICE_FAILURE, "서비스 장애"),
            option(RefundReasonCode.OTHER, "기타")));
  }

  private static Option option(RefundReasonCode code, String label) {
    return new Option(code.name(), label);
  }
}
