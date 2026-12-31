package com.sairo.be.domain.ops.dto.request;

import com.sairo.be.global.support.PlainText;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;

@Schema(description = "인증이 취소된 사무소의 재승인 요청")
public record OpsOfficeReapproveRequest(
    @Schema(description = "재승인 사유. 이력에 남는다") @NotBlank @PlainText(max = 1000) String reason) {}
