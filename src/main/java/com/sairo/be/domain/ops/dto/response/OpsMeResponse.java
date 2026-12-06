package com.sairo.be.domain.ops.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "로그인한 운영자 정보")
public record OpsMeResponse(
    Long operatorId,
    String name,
    List<String> roles,
    @Schema(description = "신뢰 기기 장기 로그인 기능이 켜져 있는지. 꺼져 있으면 신뢰 기기 화면을 숨긴다")
        boolean trustedDeviceEnabled) {

  public OpsMeResponse(Long operatorId, String name, List<String> roles) {
    this(operatorId, name, roles, false);
  }

  public OpsMeResponse withTrustedDeviceEnabled(boolean enabled) {
    return new OpsMeResponse(operatorId, name, roles, enabled);
  }
}
