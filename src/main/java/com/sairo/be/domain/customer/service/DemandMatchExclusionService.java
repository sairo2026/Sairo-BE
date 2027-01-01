package com.sairo.be.domain.customer.service;

import static com.sairo.be.domain.customer.service.CustomerInput.has;

import com.sairo.be.domain.customer.dto.response.DemandMatchExclusionResponses.Exclusion;
import com.sairo.be.domain.customer.dto.response.DemandMatchExclusionResponses.History;
import com.sairo.be.domain.customer.dto.response.DemandMatchExclusionResponses.HistoryItem;
import com.sairo.be.domain.customer.dto.response.DemandMatchExclusionResponses.State;
import com.sairo.be.domain.customer.entity.Customer;
import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.customer.repository.CustomerReadRepository.ConditionRow;
import com.sairo.be.domain.customer.repository.DemandMatchExclusionRepository;
import com.sairo.be.domain.customer.repository.DemandMatchExclusionRepository.ExclusionRow;
import com.sairo.be.domain.customer.repository.DemandMatchExclusionRepository.HistoryRow;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.SliceCursor;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class DemandMatchExclusionService {

  enum Reason {
    CUSTOMER_DECLINED,
    CONDITION_MISMATCH,
    ALREADY_SHOWN,
    DUPLICATE,
    OTHER
  }

  private static final Set<String> KEYS = Set.of("reason");
  private static final int MAX_ATTEMPTS = 3;
  private static final ListSort HISTORY_ORDER = new ListSort("x.id", true);

  private final DemandMatchExclusionRepository exclusionRepository;
  private final CustomerReadRepository customerReadRepository;
  private final CustomerGuard guard;
  private final MemberDisplayNames memberNames;
  private final Clock clock;
  private final TransactionTemplate writes;

  public DemandMatchExclusionService(
      DemandMatchExclusionRepository exclusionRepository,
      CustomerReadRepository customerReadRepository,
      CustomerGuard guard,
      MemberDisplayNames memberNames,
      Clock clock,
      PlatformTransactionManager transactions) {
    this.exclusionRepository = exclusionRepository;
    this.customerReadRepository = customerReadRepository;
    this.guard = guard;
    this.memberNames = memberNames;
    this.clock = clock;
    this.writes = new TransactionTemplate(transactions);
  }

  public State exclude(StaffPrincipal principal, Long conditionId, Long propertyId, JsonNode body) {
    String reason = reason(body);
    return changePair(
        principal,
        conditionId,
        propertyId,
        () -> {
          exclusionRepository.insertIfAbsent(
              principal.officeId(),
              conditionId,
              propertyId,
              reason,
              principal.membershipId(),
              now());
          return exclusionRepository
              .findActive(conditionId, propertyId)
              .map(
                  row ->
                      new State(
                          conditionId,
                          propertyId,
                          true,
                          exclusion(row, names(principal.officeId(), List.of(row)))));
        });
  }

  public State restore(StaffPrincipal principal, Long conditionId, Long propertyId) {
    return changePair(
        principal,
        conditionId,
        propertyId,
        () -> {
          exclusionRepository.restore(conditionId, propertyId, principal.membershipId(), now());
          return Optional.of(new State(conditionId, propertyId, false, null));
        });
  }

  private State changePair(
      StaffPrincipal principal,
      Long conditionId,
      Long propertyId,
      Supplier<Optional<State>> change) {
    for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
      Optional<State> changed =
          writes.execute(
              status ->
                  lockWritablePair(principal, conditionId, propertyId)
                      ? change.get()
                      : Optional.empty());
      if (changed.isPresent()) {
        return changed.get();
      }
    }
    throw new BusinessException(ErrorCode.VERSION_CONFLICT);
  }

  @Transactional(readOnly = true)
  public History history(
      StaffPrincipal principal, Long conditionId, Integer requestedSize, String cursor) {
    int size = PageQuery.of(null, requestedSize).size();
    long before = cursor == null ? Long.MAX_VALUE : SliceCursor.decode(cursor, HISTORY_ORDER).id();
    requireCustomerOf(principal, conditionId);
    List<HistoryRow> found = exclusionRepository.history(conditionId, before, size + 1);
    boolean hasNext = found.size() > size;
    List<HistoryRow> rows = hasNext ? found.subList(0, size) : found;
    Map<Long, String> names =
        names(principal.officeId(), rows.stream().map(HistoryRow::exclusion).toList());
    return new History(
        rows.stream().map(row -> historyItem(row, names)).toList(),
        size,
        hasNext,
        hasNext
            ? SliceCursor.encode(false, HISTORY_ORDER, Instant.EPOCH, rows.getLast().id())
            : null);
  }

  @Transactional(readOnly = true)
  public Map<Long, Exclusion> ofCondition(
      Long officeId, Long conditionId, Collection<Long> propertyIds) {
    return exclusions(
        officeId,
        exclusionRepository.findActiveOfCondition(conditionId, propertyIds),
        ExclusionRow::propertyId);
  }

  @Transactional(readOnly = true)
  public Map<Long, Exclusion> ofProperty(
      Long officeId, Long propertyId, Collection<Long> conditionIds) {
    return exclusions(
        officeId,
        exclusionRepository.findActiveOfProperty(propertyId, conditionIds),
        ExclusionRow::conditionId);
  }

  private Map<Long, Exclusion> exclusions(
      Long officeId, List<ExclusionRow> rows, Function<ExclusionRow, Long> key) {
    Map<Long, String> names = names(officeId, rows);
    return rows.stream().collect(Collectors.toMap(key, row -> exclusion(row, names)));
  }

  private boolean lockWritablePair(StaffPrincipal principal, Long conditionId, Long propertyId) {
    Long officeId = principal.officeId();
    if (!exclusionRepository.lockProperty(officeId, propertyId)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    Customer customer =
        guard.lock(officeId, guard.finalId(officeId, requireCondition(conditionId).customerId()));
    if (guard.finalId(officeId, requireCondition(conditionId).customerId()) != customer.getId()) {
      return false;
    }
    requireVisible(principal, customer);
    guard.requireNotArchived(customer);
    return true;
  }

  private ConditionRow requireCondition(Long conditionId) {
    return customerReadRepository
        .findCondition(conditionId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private static void requireVisible(StaffPrincipal principal, Customer customer) {
    if (!DemandMatchRules.seesDemand(principal, customer.getManagingMembershipId())) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  private void requireCustomerOf(StaffPrincipal principal, Long conditionId) {
    Long officeId = principal.officeId();
    ConditionRow condition = requireCondition(conditionId);
    guard.find(officeId, condition.customerId());
    requireVisible(
        principal, guard.find(officeId, guard.finalId(officeId, condition.customerId())));
  }

  private Map<Long, String> names(Long officeId, List<ExclusionRow> rows) {
    return memberNames.names(
        officeId,
        rows.stream()
            .flatMap(row -> Stream.of(row.excludedByMembershipId(), row.restoredByMembershipId()))
            .filter(Objects::nonNull)
            .collect(Collectors.toSet()));
  }

  private static Exclusion exclusion(ExclusionRow row, Map<Long, String> names) {
    return new Exclusion(
        row.reason(),
        TimeRules.toDisplayOffset(row.excludedAt()),
        names.get(row.excludedByMembershipId()));
  }

  private static HistoryItem historyItem(HistoryRow row, Map<Long, String> names) {
    ExclusionRow exclusion = row.exclusion();
    return new HistoryItem(
        exclusion.propertyId(),
        row.propertyName(),
        exclusion.reason(),
        TimeRules.toDisplayOffset(exclusion.excludedAt()),
        names.get(exclusion.excludedByMembershipId()),
        TimeRules.toDisplayOffset(exclusion.restoredAt()),
        exclusion.restoredByMembershipId() == null
            ? null
            : names.get(exclusion.restoredByMembershipId()));
  }

  private static String reason(JsonNode body) {
    if (body == null) {
      return null;
    }
    CustomerInput.requireObject(body, KEYS);
    if (!has(body, "reason") || body.get("reason").isNull()) {
      return null;
    }
    return CustomerInput.enumValue(body, "reason", Reason.class).name();
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }
}
