package com.sairo.be.domain.migration.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "원본 줄 수·금액과 저장 결과를 맞춰 본 결과다.")
public record ImportReconciliationResponse(
    boolean executed,
    boolean matched,
    Rows rows,
    long savedRecords,
    List<ContractGroup> contracts) {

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

  public record Amounts(long salePrice, long depositAmount, long monthlyRentAmount) {}
}
