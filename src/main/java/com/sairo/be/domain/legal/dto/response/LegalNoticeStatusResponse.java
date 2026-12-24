package com.sairo.be.domain.legal.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "현재 계정의 법적 고지 확인 상태")
public record LegalNoticeStatusResponse(
    @Schema(
            description =
                "다음 로그인 때 기존 이용자 변경 고지(EXISTING_USER_NOTICE)를 보여야 하면 true. 계정당 한 번이며 버전과 무관하게 한 번이라도 기록이 있으면 false")
        boolean legalNoticePending,
    @Schema(description = "경로별 확인 상태") List<Route> routes) {

  @Schema(description = "한 경로의 확인 상태")
  public record Route(
      @Schema(description = "경로 코드") String routeCode,
      @Schema(description = "확인 항목 코드") String itemCode,
      @Schema(description = "현행 문구 버전") String currentVersion,
      @Schema(description = "현행 버전을 이미 확인했으면 true") boolean confirmedCurrent,
      @Schema(description = "가장 최근에 확인한 문구 버전", nullable = true) String confirmedVersion,
      @Schema(description = "이전 버전만 확인해 다시 확인이 필요하면 true") boolean reconfirmationRequired) {}
}
