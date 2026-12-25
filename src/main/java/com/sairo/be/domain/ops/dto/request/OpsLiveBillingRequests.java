package com.sairo.be.domain.ops.dto.request;

import com.sairo.be.global.support.PlainText;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;

/** 사무소 단위 실결제 개방과 닫기 요청 본문이다. */
public final class OpsLiveBillingRequests {

  private OpsLiveBillingRequests() {}

  @Schema(description = "사무소 실결제 개방 사유")
  public record LiveBillingOpenRequest(
      @Schema(description = "개방 근거") @NotBlank @PlainText(max = 500) String reason) {}

  @Schema(description = "사무소 실결제 닫기 사유와 확인")
  public record LiveBillingCloseRequest(
      @Schema(description = "닫는 근거") @NotBlank @PlainText(max = 500) String reason,
      @Schema(
              description =
                  "첫 결제를 마친 사무소를 닫을 때만 true로 보낸다. 닫으면 연체 시 수동 재시도 결제와 카드 재등록이 막힐 수 있음을 확인했다는 뜻이다")
          Boolean confirmOpenPaidSubscription) {}
}
