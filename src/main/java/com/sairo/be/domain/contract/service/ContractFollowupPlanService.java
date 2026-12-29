package com.sairo.be.domain.contract.service;

import com.sairo.be.domain.contract.dto.response.ContractFollowupPlanResponse;
import com.sairo.be.domain.contract.dto.response.ContractFollowupPlanResponse.PlanItem;
import com.sairo.be.domain.contract.dto.response.ContractFollowupPlanResponse.SettlementMonths;
import com.sairo.be.domain.contract.entity.ContractRow;
import com.sairo.be.domain.contract.entity.ContractStatus;
import com.sairo.be.domain.contract.entity.SettlementStatus;
import com.sairo.be.domain.contract.repository.ContractRepository;
import com.sairo.be.domain.contract.repository.ContractScheduleRepository;
import com.sairo.be.domain.contract.repository.ContractScheduleRepository.Installment;
import com.sairo.be.domain.contract.repository.ContractScheduleRepository.WorkTask;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class ContractFollowupPlanService {

  private final ContractRepository contracts;
  private final ContractScheduleRepository schedules;
  private final ContractSupport support;

  public ContractFollowupPlanService(
      ContractRepository contracts, ContractScheduleRepository schedules, ContractSupport support) {
    this.contracts = contracts;
    this.schedules = schedules;
    this.support = support;
  }

  @Transactional(readOnly = true)
  public ContractFollowupPlanResponse plan(StaffPrincipal principal, Long contractId) {
    ContractRow row =
        contracts
            .find(principal.officeId(), contractId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    List<Installment> installments = schedules.installments(contractId);
    LocalDate contractBalance = row.values().balanceDueDate();
    LocalDate scheduledBalance = firstBalanceDate(installments);
    boolean active =
        row.contractStatus() == ContractStatus.SIGNED && row.duplicateExcludedAt() == null;
    return new ContractFollowupPlanResponse(
        row.id(),
        support.extendedFollowups(),
        row.settlementStatus().name(),
        contractBalance != null
            && scheduledBalance != null
            && !contractBalance.equals(scheduledBalance),
        active ? items(principal, row, installments) : List.of(),
        new SettlementMonths(
            active ? month(contractBalance) : null,
            active && row.dealType().isLease() ? month(row.values().leaseEndDate()) : null),
        row.version());
  }

  private List<PlanItem> items(
      StaffPrincipal principal, ContractRow row, List<Installment> installments) {
    LocalDate today = ContractSupport.today(support.now());
    Map<String, WorkTask> tasks =
        schedules.workTasks(principal.officeId(), row.id()).stream()
            .collect(
                Collectors.toMap(WorkTask::sourceType, Function.identity(), (first, next) -> next));
    List<PlanItem> items = new ArrayList<>();
    Installment nextInterim =
        installments.stream()
            .filter(i -> "INTERIM".equals(i.installmentType()))
            .filter(i -> !i.paid() && i.scheduledDate() != null)
            .min(
                Comparator.comparing(Installment::scheduledDate)
                    .thenComparing(Installment::sequenceNo))
            .orElse(null);
    for (Installment interim : installments) {
      if ("INTERIM".equals(interim.installmentType())) {
        items.add(
            item(
                "INTERIM",
                interim.sequenceNo(),
                interim.scheduledDate(),
                interim.paid(),
                Objects.equals(interim, nextInterim) ? tasks.get("CONTRACT_INTERIM") : null,
                today));
      }
    }
    LocalDate balance = balanceDate(row.values().balanceDueDate(), installments);
    boolean settled =
        row.settlementStatus() == SettlementStatus.COMPLETE
            || row.settlementStatus() == SettlementStatus.NONE;
    items.add(item("BALANCE", null, balance, settled, tasks.get("CONTRACT_BALANCE"), today));
    if (row.dealType().isLease()) {
      WorkTask moveIn = tasks.get("CONTRACT_MOVE_IN");
      if (row.previousContractId() == null) {
        items.add(
            item(
                "MOVE_IN",
                null,
                row.values().leaseStartDate(),
                moveIn != null && "DONE".equals(moveIn.status()),
                moveIn,
                today));
      }
      items.add(
          item(
              "LEASE_EXPIRY",
              null,
              row.values().leaseEndDate(),
              false,
              tasks.get("CONTRACT_MATURITY"),
              today));
    }
    items.sort(
        Comparator.comparing(
            PlanItem::dueDate, Comparator.nullsLast(Comparator.<LocalDate>naturalOrder())));
    return List.copyOf(items);
  }

  private static PlanItem item(
      String kind, Integer sequenceNo, LocalDate due, boolean done, WorkTask task, LocalDate now) {
    String state =
        done ? "DONE" : due == null ? "UNDATED" : due.isBefore(now) ? "OVERDUE" : "UPCOMING";
    return new PlanItem(
        kind,
        sequenceNo,
        due,
        due == null ? null : ChronoUnit.DAYS.between(now, due),
        state,
        task == null ? null : task.taskId(),
        task == null ? null : task.status());
  }

  private static LocalDate balanceDate(LocalDate contractDate, List<Installment> installments) {
    List<Installment> balances =
        installments.stream().filter(i -> "BALANCE".equals(i.installmentType())).toList();
    if (contractDate != null && balances.stream().noneMatch(Installment::paid)) {
      return contractDate;
    }
    return balances.stream()
        .filter(i -> !i.paid())
        .map(Installment::scheduledDate)
        .filter(Objects::nonNull)
        .min(Comparator.naturalOrder())
        .or(() -> Optional.ofNullable(contractDate))
        .or(
            () ->
                balances.stream()
                    .map(Installment::scheduledDate)
                    .filter(Objects::nonNull)
                    .max(Comparator.naturalOrder()))
        .orElse(null);
  }

  private static LocalDate firstBalanceDate(List<Installment> installments) {
    return installments.stream()
        .filter(i -> "BALANCE".equals(i.installmentType()))
        .map(Installment::scheduledDate)
        .filter(Objects::nonNull)
        .min(Comparator.naturalOrder())
        .orElse(null);
  }

  private static String month(LocalDate date) {
    return date == null ? null : YearMonth.from(date).toString();
  }
}
