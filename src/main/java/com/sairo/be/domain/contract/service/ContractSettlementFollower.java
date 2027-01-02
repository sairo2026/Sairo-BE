package com.sairo.be.domain.contract.service;

import com.sairo.be.domain.contract.entity.ContractRow;
import com.sairo.be.domain.contract.entity.SettlementStatus;
import com.sairo.be.domain.contract.repository.ContractHistoryRepository;
import com.sairo.be.domain.contract.repository.ContractRepository;
import com.sairo.be.domain.contract.repository.ContractScheduleRepository;
import com.sairo.be.domain.contract.repository.ContractScheduleRepository.Installment;
import java.time.Instant;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
class ContractSettlementFollower {

  static final String AUTO_SETTLEMENT_REASON = "잔금 지급 기록에 따라 변경";

  private final ContractRepository contracts;
  private final ContractHistoryRepository histories;
  private final ContractScheduleRepository installments;

  ContractSettlementFollower(
      ContractRepository contracts,
      ContractHistoryRepository histories,
      ContractScheduleRepository installments) {
    this.contracts = contracts;
    this.histories = histories;
    this.installments = installments;
  }

  void follow(
      ContractRow row,
      boolean raiseAllowed,
      boolean lowerAllowed,
      Long actorMembershipId,
      Instant now) {
    List<Installment> balances =
        installments.installments(row.id()).stream()
            .filter(
                i ->
                    ContractPaymentService.InstallmentType.BALANCE
                        .name()
                        .equals(i.installmentType()))
            .toList();
    if (balances.isEmpty()) {
      return;
    }
    SettlementStatus current = row.settlementStatus();
    SettlementStatus derived = derive(balances);
    boolean raise =
        raiseAllowed
            && current != SettlementStatus.NONE
            && derived != SettlementStatus.SCHEDULED
            && derived.ordinal() > current.ordinal();
    boolean lower =
        lowerAllowed
            && current != SettlementStatus.NONE
            && derived.ordinal() < current.ordinal()
            && histories.settlementChangedAutomatically(row.id());
    if (!raise && !lower) {
      return;
    }
    histories.insertAutomaticSettlement(
        row.id(), current.name(), derived.name(), AUTO_SETTLEMENT_REASON, actorMembershipId, now);
    contracts.updateStatus(row.id(), row.contractStatus(), row.leasePeriodStatus(), derived, now);
  }

  static SettlementStatus derive(List<Installment> balances) {
    if (balances.stream().allMatch(Installment::paid)) {
      return SettlementStatus.COMPLETE;
    }
    return balances.stream().anyMatch(i -> i.paidAmount() > 0)
        ? SettlementStatus.PARTIAL
        : SettlementStatus.SCHEDULED;
  }
}
