package com.sairo.be.domain.auth.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "본인이 등록한 모바일 기기 목록")
public record DeviceListResponse(@Schema(description = "등록 순서") List<DeviceResponse> items) {}
