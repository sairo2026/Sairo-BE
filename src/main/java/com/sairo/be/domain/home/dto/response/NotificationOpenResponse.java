package com.sairo.be.domain.home.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "누른 알림이 가리키는 화면. 열 수 없으면 종류와 대상을 담지 않는다")
public record NotificationOpenResponse(
    Long notificationId,
    @Schema(description = "지금 열 수 있는지") boolean available,
    @Schema(
            description = "열 수 없는 까닭. 다른 사무소의 알림이면 OTHER_OFFICE, 권한이나 대상이 없으면 UNAVAILABLE",
            allowableValues = {"OTHER_OFFICE", "UNAVAILABLE"},
            nullable = true)
        String reason,
    @Schema(description = "알림 종류", nullable = true) String type,
    @Schema(description = "이동 대상 종류. 대상이 없으면 NONE") String targetType,
    @Schema(description = "이동 대상 번호", nullable = true) Long targetId) {}
