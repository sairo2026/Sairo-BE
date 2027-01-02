package com.sairo.be.domain.home.service;

import com.sairo.be.domain.home.entity.TaskSourceType;
import com.sairo.be.domain.home.entity.TaskStatus;
import com.sairo.be.domain.home.repository.ContractTaskSourceRepository;
import com.sairo.be.domain.home.repository.ContractTaskSourceRepository.ContractSource;
import com.sairo.be.domain.home.repository.TaskRepository;
import com.sairo.be.domain.home.repository.TaskRepository.TaskRow;
import com.sairo.be.domain.home.repository.TaskRepository.TaskValues;
import com.sairo.be.global.config.ContractFollowupSettings;
import com.sairo.be.global.port.ContractWorkHooks;
import com.sairo.be.global.support.ContractDues;
import com.sairo.be.global.support.ContractDues.Action;
import com.sairo.be.global.support.ContractDues.Due;
import com.sairo.be.global.support.ContractDues.State;
import com.sairo.be.global.support.ContractDues.Step;
import com.sairo.be.global.support.ContractDues.Work;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 계약 원천 자동 업무다. 잔금 예정 업무(CONTRACT_BALANCE)는 체결 계약에 잔금 예정일이 있으면, 임대 만기 업무(CONTRACT_MATURITY)는 체결된
 * 전세·월세의 만기가 오늘부터 90일 안이면 계약마다 하나씩 둔다. 원천이 바뀌면 같은 업무를 고치고 조건에서 벗어나면 미완료 업무를 취소한다. 업무 체크는 계약을 바꾸지
 * 않는다.
 */
@Profile("!migrate")
@Service
public class ContractWorkHookService implements ContractWorkHooks {

  static final String BALANCE_PREFIX = "잔금 예정 · ";
  static final String MATURITY_PREFIX = "임대 만기 · ";
  static final String MOVE_IN_PREFIX = "입주 확인 · ";
  public static final long MATURITY_WINDOW_DAYS = 90;

  private final ContractTaskSourceRepository sourceRepository;
  private final TaskRepository taskRepository;
  private final Clock clock;
  private final ContractDues dues;
  private final ContractFollowupSettings settings;

  public ContractWorkHookService(
      ContractTaskSourceRepository sourceRepository,
      TaskRepository taskRepository,
      Clock clock,
      ContractDues dues,
      ContractFollowupSettings settings) {
    this.sourceRepository = sourceRepository;
    this.taskRepository = taskRepository;
    this.clock = clock;
    this.dues = dues;
    this.settings = settings;
  }

  @Override
  @Transactional
  public void contractChanged(Long contractId) {
    synchronize(contractId, null);
  }

  @Override
  @Transactional
  public void contractPaymentChanged(Long contractId, Due before) {
    if (settings.extended()) {
      synchronize(contractId, before);
    }
  }

  private void synchronize(Long contractId, Due before) {
    Optional<ContractSource> found = sourceRepository.find(contractId);
    if (found.isEmpty()) {
      return;
    }
    ContractSource source = found.get();
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    LocalDate today = TimeRules.displayDate(now);
    boolean active = "SIGNED".equals(source.contractStatus()) && !source.excluded();
    LocalDate maturity =
        active
                && !"SALE".equals(source.dealType())
                && source.leaseEndDate() != null
                && !source.leaseEndDate().isAfter(today.plusDays(MATURITY_WINDOW_DAYS))
            ? source.leaseEndDate()
            : null;
    if (settings.extended()) {
      follow(source, dues.find(contractId, today), before, now);
    } else {
      LocalDate balance = active ? source.balanceDueDate() : null;
      boolean settledBeforeImport =
          source.imported()
              && balance != null
              && balance.isBefore(today)
              && taskRepository
                  .lockBySource(
                      source.officeId(), TaskSourceType.CONTRACT_BALANCE.name(), contractId)
                  .isEmpty();
      sync(
          source,
          TaskSourceType.CONTRACT_BALANCE,
          BALANCE_PREFIX,
          settledBeforeImport ? null : balance,
          now);
      if (!active) {
        cancel(source, TaskSourceType.CONTRACT_INTERIM, now);
        cancel(source, TaskSourceType.CONTRACT_MOVE_IN, now);
      }
    }
    boolean expiredBeforeStart =
        settings.extended()
            && maturity != null
            && maturity.isBefore(settings.from())
            && taskRepository
                .lockBySource(
                    source.officeId(), TaskSourceType.CONTRACT_MATURITY.name(), contractId)
                .isEmpty();
    sync(
        source,
        TaskSourceType.CONTRACT_MATURITY,
        MATURITY_PREFIX,
        expiredBeforeStart ? null : maturity,
        now);
  }

  private void follow(ContractSource source, Due due, Due before, Instant now) {
    follow(
        source,
        TaskSourceType.CONTRACT_BALANCE,
        balancePrefix(due),
        due.balance(),
        before == null ? null : before.balance(),
        now);
    follow(
        source,
        TaskSourceType.CONTRACT_INTERIM,
        interimPrefix(due.interim().sequence()),
        due.interim(),
        before == null ? null : before.interim(),
        now);
    follow(
        source,
        TaskSourceType.CONTRACT_MOVE_IN,
        MOVE_IN_PREFIX,
        due.moveIn(),
        before == null ? null : before.moveIn(),
        now);
  }

  private void follow(
      ContractSource source,
      TaskSourceType type,
      String prefix,
      Step step,
      Step before,
      Instant now) {
    Optional<TaskRow> existing =
        taskRepository.lockBySource(source.officeId(), type.name(), source.contractId());
    String title = title(prefix, source.propertyName());
    Action action =
        step.next(
            existing.map(row -> work(source.contractId(), type, row, step)).orElse(null),
            before,
            settings.from());
    switch (action) {
      case CREATE -> insert(source, type, title, step.date(), now);
      case OPEN -> update(source, existing.get(), title, step.date(), TaskStatus.TODO.name(), now);
      case FINISH ->
          taskRepository.completeAutomatically(
              existing.get().id(), completed(existing.get(), now), now);
      case CANCEL -> taskRepository.update(existing.get().id(), cancelled(existing.get()), now);
      case KEEP -> {
        if (step.state() == State.OPEN || step.state() == State.SKIPPED) {
          existing
              .filter(row -> step.date().equals(row.dueDate()))
              .ifPresent(row -> update(source, row, title, step.date(), row.status(), now));
        }
      }
    }
  }

  private Work work(Long contractId, TaskSourceType type, TaskRow row, Step step) {
    return new Work(
        row.status(),
        row.dueDate(),
        row.completedAt(),
        taskRepository.completedAutomatically(row.id()),
        step.state() == State.OPEN && step.sequence() != null && row.completedAt() != null
            ? dues.sequenceAt(
                contractId, type.name().substring("CONTRACT_".length()), row.completedAt())
            : null);
  }

  static String balancePrefix(Due due) {
    Integer sequence = due.balance().sequence();
    return due.balances() > 1 && sequence != null ? "잔금 " + sequence + "차 예정 · " : BALANCE_PREFIX;
  }

  static String interimPrefix(Integer sequence) {
    return sequence == null ? "중도금 예정 · " : "중도금 " + sequence + "차 예정 · ";
  }

  private void sync(
      ContractSource source, TaskSourceType type, String prefix, LocalDate due, Instant now) {
    Optional<TaskRow> existing =
        taskRepository.lockBySource(source.officeId(), type.name(), source.contractId());
    if (due == null) {
      cancel(existing, now);
      return;
    }
    String title = title(prefix, source.propertyName());
    if (existing.isEmpty()) {
      insert(source, type, title, due, now);
      return;
    }
    TaskRow row = existing.get();
    String status =
        TaskStatus.CANCELLED.name().equals(row.status()) ? TaskStatus.TODO.name() : row.status();
    update(source, row, title, due, status, now);
  }

  private void cancel(ContractSource source, TaskSourceType type, Instant now) {
    cancel(taskRepository.lockBySource(source.officeId(), type.name(), source.contractId()), now);
  }

  private void cancel(Optional<TaskRow> existing, Instant now) {
    existing
        .filter(row -> TaskStatus.TODO.name().equals(row.status()))
        .ifPresent(row -> taskRepository.update(row.id(), cancelled(row), now));
  }

  private void insert(
      ContractSource source, TaskSourceType type, String title, LocalDate due, Instant now) {
    taskRepository.insert(
        source.officeId(),
        new TaskValues(
            title,
            source.managerMembershipId(),
            due,
            null,
            null,
            source.propertyId(),
            null,
            TaskStatus.TODO.name(),
            null),
        type.name(),
        source.contractId(),
        now);
  }

  private void update(
      ContractSource source, TaskRow row, String title, LocalDate due, String status, Instant now) {
    TaskValues next =
        new TaskValues(
            title,
            source.managerMembershipId(),
            due,
            null,
            null,
            source.propertyId(),
            row.memo(),
            status,
            TaskStatus.DONE.name().equals(status) ? row.completedAt() : null);
    if (!same(row, next)) {
      taskRepository.update(row.id(), next, now);
    }
  }

  private static TaskValues cancelled(TaskRow row) {
    return closed(row, TaskStatus.CANCELLED, null);
  }

  private static TaskValues completed(TaskRow row, Instant now) {
    return closed(row, TaskStatus.DONE, now);
  }

  private static TaskValues closed(TaskRow row, TaskStatus status, Instant completedAt) {
    return new TaskValues(
        row.title(),
        row.assigneeMembershipId(),
        row.dueDate(),
        row.dueTime(),
        row.relatedCustomerId(),
        row.relatedPropertyId(),
        row.memo(),
        status.name(),
        completedAt);
  }

  private static boolean same(TaskRow row, TaskValues next) {
    return row.title().equals(next.title())
        && row.assigneeMembershipId().equals(next.assigneeMembershipId())
        && row.dueDate().equals(next.dueDate())
        && Objects.equals(row.relatedPropertyId(), next.relatedPropertyId())
        && row.status().equals(next.status());
  }

  static String title(String prefix, String propertyName) {
    String name = propertyName == null ? "" : propertyName.strip();
    String title = prefix + name;
    return title.length() <= TaskService.TITLE_MAX
        ? title
        : title.substring(0, TaskService.TITLE_MAX);
  }
}
