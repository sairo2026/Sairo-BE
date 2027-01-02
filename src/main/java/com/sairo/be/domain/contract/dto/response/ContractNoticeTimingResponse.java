package com.sairo.be.domain.contract.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public record ContractNoticeTimingResponse(
    @Schema(description = "false이면 바꿀 수 없고 알림은 기본 시점으로만 간다.") boolean enabled,
    List<TimingItem> items,
    List<StatutoryDeadline> statutoryDeadlines) {

  public record TimingItem(
      @Schema(description = "LEASE_EXPIRY, INTERIM, BALANCE, MOVE_IN") String kind,
      @Schema(description = "항상 CONVENIENCE다. 법정 통지를 대신하지 않는 편의 알림이다.") String category,
      @Schema(description = "예정일 며칠 전에 알릴지 큰 값부터 나열한다. 비어 있으면 받지 않는다.") List<Integer> leadDays,
      List<Integer> defaultLeadDays,
      boolean custom,
      @Schema(description = "지금 이 종류의 알림이 실제로 가는지다.") boolean active,
      int minItems,
      int maxItems,
      int maxLeadDays,
      @Schema(nullable = true) OffsetDateTime changedAt) {}

  @Schema(description = "설정으로 끄거나 옮길 수 없는 법정 기한. basisDefined가 false이면 날짜 기준이 없어 알림을 제공하지 않는다.")
  public record StatutoryDeadline(
      String kind,
      String category,
      boolean configurable,
      boolean basisDefined,
      @Schema(nullable = true) List<Integer> leadDays) {}
}
