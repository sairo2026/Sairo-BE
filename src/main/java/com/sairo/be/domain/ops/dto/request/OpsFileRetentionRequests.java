package com.sairo.be.domain.ops.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class OpsFileRetentionRequests {

  private OpsFileRetentionRequests() {}

  public record HoldRequest(
      @NotBlank @Size(max = 500) String reason,
      @Min(1) @Max(90) int days,
      @Schema(description = "화면이 본 holdVersion(선택). 지금 값과 다르면 409") Long holdVersion) {}

  public record ReleaseRequest(
      @Schema(description = "해제 사유(선택). 문장은 저장하지 않고 감사 기록에 유무와 글자 수만 남긴다") @Size(max = 500)
          String reason,
      @Schema(description = "화면이 본 holdVersion(선택). 지금 값과 다르면 409") Long holdVersion) {}
}
