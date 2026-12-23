package com.sairo.be.domain.ops.dto.request;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class OpsFileRetentionRequests {

  private OpsFileRetentionRequests() {}

  public record HoldRequest(@NotBlank @Size(max = 500) String reason, @Min(1) @Max(90) int days) {}
}
