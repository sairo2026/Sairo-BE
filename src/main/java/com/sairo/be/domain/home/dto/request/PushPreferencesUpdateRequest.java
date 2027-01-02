package com.sairo.be.domain.home.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotEmpty;
import java.util.Map;

@Schema(description = "휴대폰 푸시 수신 설정 변경 요청")
public record PushPreferencesUpdateRequest(
    @Schema(description = "바꿀 묶음과 켜짐 여부. 보내지 않은 묶음은 그대로 둔다") @NotEmpty
        Map<String, Boolean> categories) {}
