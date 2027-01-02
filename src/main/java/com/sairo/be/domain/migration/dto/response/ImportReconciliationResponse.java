package com.sairo.be.domain.migration.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "원본 줄 수·금액과 저장 결과를 맞춰 본 결과다.")
public record ImportReconciliationResponse(
    boolean executed,
    boolean matched,
    Rows rows,
    long savedRecords,
    List<ContractGroup> contracts,
    List<OfferGroup> offers,
    @Schema(nullable = true) Managers managers,
    @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(nullable = true, description = "매물은 저장했지만 거래유형이나 금액을 읽지 못해 거래 조건을 비운 줄 수")
        Long dealNotSavedRows) {

  public record Rows(long total, long succeeded, long failed, long skipped, long unprocessed) {}

  public record ContractGroup(
      String dealType,
      long sourceRows,
      long savedContracts,
      long endedContracts,
      long sellerLinked,
      long buyerLinked,
      Amounts source,
      Amounts saved) {}

  public record OfferGroup(
      String dealType, long sourceRows, long savedOffers, Amounts source, Amounts saved) {}

  @Schema(description = "unresolvedRows는 매물은 저장했지만 담당자를 정하지 못해 비운 줄 수이고, 아래 세 건수의 합이다.")
  public record Managers(
      long sourceRows,
      long savedRows,
      long unresolvedRows,
      long notFoundRows,
      long ambiguousRows,
      long unavailableRows) {}

  public record Amounts(long salePrice, long depositAmount, long monthlyRentAmount) {}
}
