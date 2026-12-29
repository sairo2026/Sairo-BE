package com.sairo.be.domain.contract.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public final class ContractChecklistResponses {

  private ContractChecklistResponses() {}

  @Schema(name = "ContractChecklistStatutoryDeadline", description = "법정 기한은 계산하거나 제공하지 않는다.")
  public record StatutoryDeadline(boolean provided, String message) {

    public static StatutoryDeadline notProvided() {
      return new StatutoryDeadline(false, "법정 기한은 제공하지 않습니다.");
    }
  }

  @Schema(name = "ContractChecklistSettingItem")
  public record SettingItem(
      @Schema(description = "MOVE_OUT, UTILITY_SETTLEMENT, REPORT_FILING") String kind,
      boolean active) {}

  @Schema(name = "ContractChecklistSettingResponse")
  public record Setting(
      @Schema(description = "false이면 이 서버에서 확인 목록을 쓸 수 없다.") boolean enabled,
      List<SettingItem> items,
      StatutoryDeadline statutoryDeadline) {}

  @Schema(name = "ContractChecklistItem")
  public record Item(
      String kind,
      @Schema(description = "OPEN, DONE, NOT_APPLICABLE") String status,
      long version,
      @Schema(nullable = true) OffsetDateTime recordedAt,
      @Schema(nullable = true) String recordedByName) {}

  @Schema(name = "ContractChecklistResponse")
  public record Checklist(
      boolean enabled,
      Long contractId,
      @Schema(description = "초안, 취소·무효, 중복 제외한 계약이면 false다.") boolean editable,
      List<Item> items,
      StatutoryDeadline statutoryDeadline) {}
}
