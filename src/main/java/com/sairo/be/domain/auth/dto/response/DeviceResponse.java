package com.sairo.be.domain.auth.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;

@Schema(description = "등록된 모바일 기기. 푸시 토큰은 담지 않는다")
public record DeviceResponse(
    @Schema(description = "기기 등록 ID") Long id,
    @Schema(description = "IOS 또는 ANDROID") String platform,
    @Schema(description = "등록 때 보낸 앱 빌드 번호") int appBuild,
    @Schema(description = "등록 때 보낸 앱 버전", nullable = true) String appVersion,
    @Schema(description = "기기 표시 이름", nullable = true) String deviceLabel,
    @Schema(description = "처음 등록한 시각") OffsetDateTime createdAt,
    @Schema(description = "마지막으로 등록한 시각") OffsetDateTime lastRegisteredAt) {}
