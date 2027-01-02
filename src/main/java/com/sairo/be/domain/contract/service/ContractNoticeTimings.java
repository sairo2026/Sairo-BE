package com.sairo.be.domain.contract.service;

import com.sairo.be.domain.contract.entity.ContractNoticeKind;
import com.sairo.be.domain.contract.repository.ContractNoticeTimingRepository;
import com.sairo.be.domain.contract.repository.ContractNoticeTimingRepository.TimingRow;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ContractNoticeTimings {

  static final String SETTING_CHANGED = "SETTING_CHANGED";
  private static final int REVISION_BATCH = 1000;

  record Stage(
      Long officeId,
      ContractNoticeKind kind,
      Long contractId,
      LocalDate dueDate,
      int leadDays,
      Instant scheduleCreatedAt) {

    boolean followsContractDate() {
      return scheduleCreatedAt == null && kind.contractDateKey() != null;
    }
  }

  private record Key(Long officeId, ContractNoticeKind kind) {}

  private final ContractNoticeTimingRepository repository;
  private final boolean enabled;

  public ContractNoticeTimings(
      ContractNoticeTimingRepository repository,
      @Value("${sairo.contract.notice-timing-enabled:false}") boolean enabled) {
    this.repository = repository;
    this.enabled = enabled;
  }

  boolean enabled() {
    return enabled;
  }

  void requireEnabled() {
    if (!enabled) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  Plan plan(Collection<Long> officeIds) {
    Map<Key, TimingRow> rows = new HashMap<>();
    if (enabled) {
      repository
          .findByOffices(officeIds)
          .forEach(row -> rows.put(new Key(row.officeId(), row.kind()), row));
    }
    return new Plan(rows);
  }

  final class Plan {

    private final Map<Key, TimingRow> rows;

    private Plan(Map<Key, TimingRow> rows) {
      this.rows = rows;
    }

    List<Integer> stages(Long officeId, ContractNoticeKind kind) {
      TimingRow row = rows.get(new Key(officeId, kind));
      return ascending(
          row == null || row.leadDays() == null ? kind.defaultLeadDays() : row.leadDays());
    }

    <T> List<T> withoutPassed(List<T> items, Function<T, Stage> stageOf) {
      if (rows.isEmpty()) {
        return items;
      }
      Map<ContractNoticeKind, TreeSet<Long>> suspects = new EnumMap<>(ContractNoticeKind.class);
      for (T item : items) {
        Stage stage = stageOf.apply(item);
        if (passedBeforeChange(stage) && stage.followsContractDate()) {
          suspects.computeIfAbsent(stage.kind(), kind -> new TreeSet<>()).add(stage.contractId());
        }
      }
      Map<ContractNoticeKind, Map<Long, Instant>> changed = new EnumMap<>(ContractNoticeKind.class);
      suspects.forEach((kind, ids) -> changed.put(kind, dateChangedAt(kind, List.copyOf(ids))));
      List<T> kept = new ArrayList<>();
      for (T item : items) {
        Stage stage = stageOf.apply(item);
        if (!passedBeforeChange(stage)
            || !changed
                .getOrDefault(stage.kind(), Map.of())
                .getOrDefault(stage.contractId(), Instant.MIN)
                .isBefore(changedAt(stage))) {
          kept.add(item);
        }
      }
      return kept;
    }

    private Map<Long, Instant> dateChangedAt(ContractNoticeKind kind, List<Long> ids) {
      Map<Long, Instant> result = new HashMap<>();
      for (int from = 0; from < ids.size(); from += REVISION_BATCH) {
        result.putAll(
            repository.dateChangedAt(
                ids.subList(from, Math.min(from + REVISION_BATCH, ids.size())),
                kind.contractDateKey()));
      }
      return result;
    }

    private boolean passedBeforeChange(Stage stage) {
      Instant changedAt = changedAt(stage);
      return changedAt != null
          && stage.dueDate().minusDays(stage.leadDays()).isBefore(ContractSupport.today(changedAt))
          && (stage.scheduleCreatedAt() == null || stage.scheduleCreatedAt().isBefore(changedAt));
    }

    private Instant changedAt(Stage stage) {
      TimingRow row = rows.get(new Key(stage.officeId(), stage.kind()));
      return row == null ? null : row.changedAt();
    }
  }

  static List<Integer> ascending(List<Integer> days) {
    return List.copyOf(new TreeSet<>(days));
  }
}
