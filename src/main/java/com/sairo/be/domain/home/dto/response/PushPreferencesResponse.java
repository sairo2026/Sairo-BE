package com.sairo.be.domain.home.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;

@Schema(description = "휴대폰 푸시 수신 설정")
public record PushPreferencesResponse(
    @Schema(description = "끄고 켤 수 있는 묶음과 켜짐 여부") Map<String, Boolean> categories,
    @Schema(description = "끌 수 없는 묶음") List<String> mandatory) {}
