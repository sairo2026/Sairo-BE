package com.sairo.be.domain.auth.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@Schema(description = "내 모바일 기기 해제 요청")
public record AccountDeviceUnregisterRequest(
    @Schema(description = "등록할 때 보낸 기기 식별자")
        @NotNull
        @Size(min = 16, max = 512)
        @Pattern(regexp = "^[A-Za-z0-9:_.=+/-]+$")
        String token) {

  @Override
  public String toString() {
    return "AccountDeviceUnregisterRequest[***]";
  }
}
