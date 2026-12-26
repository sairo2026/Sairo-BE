package com.sairo.be.domain.auth.dto.request;

import com.sairo.be.domain.auth.entity.MobilePlatform;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@Schema(description = "모바일 기기 푸시 토큰 등록 요청")
public record DeviceRegisterRequest(
    @Schema(description = "IOS 또는 ANDROID") @NotNull MobilePlatform platform,
    @Schema(description = "푸시 토큰. 응답·로그에 다시 나오지 않는다")
        @NotNull @Size(min = 32, max = 512) @Pattern(regexp = "^[A-Za-z0-9:_.=+/-]+$") String token,
    @Schema(description = "앱 빌드 번호") @NotNull @Min(0) @Max(999_999_999) Integer appBuild,
    @Schema(description = "앱 버전 문자열", nullable = true)
        @Size(max = 30) @Pattern(regexp = "^[0-9A-Za-z._+-]+$") String appVersion,
    @Schema(description = "기기 표시 이름", nullable = true) @Size(max = 60) String deviceLabel) {

  @Override
  public String toString() {
    return "DeviceRegisterRequest[platform=" + platform + ", appBuild=" + appBuild + "]";
  }
}
