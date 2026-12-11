package com.sairo.be.domain.ops.dto.request;

import com.sairo.be.global.support.PlainText;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** 내부 시험 사무소 분류와 거래 주석 요청 본문이다. */
public final class OpsInternalTestRequests {

  private OpsInternalTestRequests() {}

  @Schema(description = "내부 시험 사무소 분류 또는 해제 사유")
  public record InternalTestOfficeRequest(
      @Schema(description = "분류·해제 근거") @NotBlank @PlainText(max = 500) String reason) {}

  @Schema(description = "내부 시험 사무소의 청구서 또는 환불에 남기는 주석")
  public record InternalTestAnnotationRequest(
      @Schema(
              description = "주석 대상 종류",
              allowableValues = {"INVOICE", "REFUND"})
          @NotBlank
          @Pattern(regexp = "INVOICE|REFUND")
          String targetType,
      @Schema(description = "청구서 ID 또는 환불 신청 ID") @NotNull Long targetId,
      @Schema(description = "주석 내용") @NotBlank @PlainText(max = 500) String note) {}
}
