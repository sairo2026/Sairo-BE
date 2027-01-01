package com.sairo.be.domain.contract.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.util.List;

@Schema(description = "계약의 중도금·잔금·입주·임대 만기 일정이다. 업무를 돕는 안내이며 법정 기한이 아니다.")
public record ContractFollowupPlanResponse(
    Long contractId,
    @Schema(description = "중도금·입주 자동 업무와 일정 알림을 쓸 수 있는지") boolean extendedTasksEnabled,
    @Schema(allowableValues = {"UNDECIDED", "SCHEDULED", "PARTIAL", "COMPLETE", "NONE"})
        String settlementStatus,
    @Schema(description = "계약의 잔금 예정일과 대금 예정표의 잔금 날짜가 다른지") boolean balanceDateMismatch,
    List<PlanItem> items,
    SettlementMonths settlementMonths,
    long version) {

  @Schema(description = "일정 한 건(ContractFollowupPlanItem)이다.")
  public record PlanItem(
      @Schema(allowableValues = {"INTERIM", "BALANCE", "MOVE_IN", "LEASE_EXPIRY"}) String kind,
      @Schema(nullable = true, description = "중도금 회차") Integer sequenceNo,
      @Schema(nullable = true) LocalDate dueDate,
      @Schema(nullable = true) Long daysLeft,
      @Schema(allowableValues = {"UPCOMING", "OVERDUE", "DONE", "UNDATED"}) String state,
      @Schema(nullable = true) Long taskId,
      @Schema(
              nullable = true,
              allowableValues = {"TODO", "DONE", "CANCELLED"})
          String taskStatus) {}

  @Schema(description = "이 계약이 잡히는 월말결산의 달(ContractSettlementMonths)이다. YYYY-MM 형식이다.")
  public record SettlementMonths(
      @Schema(nullable = true) String agreedFee, @Schema(nullable = true) String leaseMaturity) {}
}
