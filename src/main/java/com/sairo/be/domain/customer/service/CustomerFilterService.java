package com.sairo.be.domain.customer.service;

import com.sairo.be.domain.customer.dto.response.CustomerFilterResponse;
import com.sairo.be.domain.customer.repository.CustomerFilterRepository;
import com.sairo.be.domain.customer.repository.CustomerFilterRepository.Filter;
import com.sairo.be.domain.customer.repository.CustomerFilterRepository.FilterRow;
import com.sairo.be.domain.customer.repository.CustomerFilterRepository.Position;
import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.support.InputRules;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.global.support.Seek;
import com.sairo.be.global.support.SharedTaskVisibility;
import com.sairo.be.global.support.SliceCursor;
import com.sairo.be.global.support.TimeRules;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class CustomerFilterService {

  public record Criteria(
      Long managingMembershipId,
      String role,
      String dealType,
      Long categoryId,
      String region,
      Long budgetMin,
      Long budgetMax,
      String keyword,
      boolean archived) {}

  private static final Set<String> ROLES = Set.of("DEMAND", "OWNER", "OCCUPANT");
  private static final Set<String> DEAL_TYPES = Set.of("SALE", "JEONSE", "MONTHLY");
  private static final Map<String, String> SORTS =
      Map.of("updatedAt", "c.updated_at", "createdAt", "c.created_at");
  private static final ListSort DEFAULT_SORT = ListSort.parse("updatedAt,desc", SORTS);

  private final CustomerFilterRepository repository;
  private final CustomerReadRepository readRepository;
  private final MemberDisplayNames displayNames;
  private final RecordScope recordScope;
  private final int budget;

  public CustomerFilterService(
      CustomerFilterRepository repository,
      CustomerReadRepository readRepository,
      MemberDisplayNames displayNames,
      RecordScope recordScope,
      @Value("${sairo.customer.filter-scan-budget:20000}") int budget) {
    this.repository = repository;
    this.readRepository = readRepository;
    this.displayNames = displayNames;
    this.recordScope = recordScope;
    this.budget = budget;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public CustomerFilterResponse filter(
      StaffPrincipal principal, Criteria criteria, String requestedSort, String cursor, int size) {
    long officeId = principal.officeId();
    Filter filter = parse(officeId, criteria, recordScope.member(principal));
    ListSort sort = Objects.requireNonNullElse(ListSort.parse(requestedSort, SORTS), DEFAULT_SORT);
    Position after = decode(cursor, sort);
    readRepository.useCustomPlans();
    List<FilterRow> rows = repository.find(filter, sort, after, budget, size + 1);
    boolean full = rows.size() > size;
    List<FilterRow> shown = full ? rows.subList(0, size) : rows;
    Optional<Position> next =
        full
            ? Optional.of(shown.get(size - 1)).map(row -> position(row, sort))
            : repository.scanEnd(filter, sort, after, budget);
    String emptyReason = null;
    if (shown.isEmpty() && next.isEmpty() && after == null) {
      emptyReason =
          filter.visibleTo() != null || repository.anyCustomer(officeId, filter.archived())
              ? "NO_MATCH"
              : "NO_CUSTOMERS";
    }
    return new CustomerFilterResponse(
        items(principal, shown, filter.visibleTo()),
        next.map(position -> SliceCursor.encode(false, sort, position.at(), position.id()))
            .orElse(null),
        next.isPresent(),
        !full && next.isPresent(),
        emptyReason);
  }

  private List<CustomerFilterResponse.Item> items(
      StaffPrincipal principal, List<FilterRow> rows, Long visibleTo) {
    long officeId = principal.officeId();
    Map<Long, CustomerReadRepository.RoleFlags> roles =
        readRepository.findRoles(officeId, rows.stream().map(FilterRow::id).toList());
    Map<Long, CustomerReadRepository.ContactDates> contacts =
        readRepository.findContactDates(
            officeId,
            rows.stream().map(FilterRow::id).toList(),
            SharedTaskVisibility.viewer(principal),
            visibleTo);
    Map<Long, String> names =
        displayNames.names(
            officeId, rows.stream().map(FilterRow::managerId).collect(Collectors.toSet()));
    return rows.stream()
        .map(
            row ->
                new CustomerFilterResponse.Item(
                    row.id(),
                    row.name(),
                    row.corporation(),
                    row.phone(),
                    CustomerDetailAssembler.rolesOf(roles.get(row.id())),
                    row.managerId(),
                    names.get(row.managerId()),
                    TimeRules.toDisplayOffset(row.deletedAt()),
                    TimeRules.toDisplayOffset(row.createdAt()),
                    TimeRules.toDisplayOffset(row.updatedAt()),
                    row.version(),
                    TimeRules.toDisplayOffset(contacts.get(row.id()).lastContactAt()),
                    contacts.get(row.id()).nextContactOn()))
        .toList();
  }

  private static Filter parse(long officeId, Criteria criteria, Long visibleTo) {
    if (criteria.role() != null && !ROLES.contains(criteria.role())) {
      throw CustomerInput.invalid("role", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
    }
    if (criteria.dealType() != null && !DEAL_TYPES.contains(criteria.dealType())) {
      throw CustomerInput.invalid("dealType", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
    }
    if (criteria.budgetMin() != null && criteria.budgetMin() < 0) {
      throw CustomerInput.invalid("budgetMin", FieldErrorCode.OUT_OF_RANGE, "0 이상이어야 합니다.");
    }
    if (criteria.budgetMax() != null
        && (criteria.budgetMax() < 0
            || (criteria.budgetMin() != null && criteria.budgetMin() > criteria.budgetMax()))) {
      throw CustomerInput.invalid(
          "budgetMax", FieldErrorCode.OUT_OF_RANGE, "예산 상한이 하한보다 작을 수 없습니다.");
    }
    if (criteria.dealType() == null
        && (criteria.budgetMin() != null || criteria.budgetMax() != null)) {
      throw CustomerInput.invalid(
          "dealType", FieldErrorCode.REQUIRED, "예산으로 찾을 때는 거래 종류를 함께 골라야 합니다.");
    }
    return new Filter(
        officeId,
        criteria.managingMembershipId(),
        criteria.role(),
        criteria.dealType(),
        criteria.categoryId(),
        text("region", criteria.region()),
        criteria.budgetMin(),
        criteria.budgetMax(),
        text("keyword", criteria.keyword()),
        criteria.archived(),
        visibleTo);
  }

  private static String text(String field, String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String stripped = value.strip();
    if (InputRules.length(stripped) > InputRules.NAME_MAX) {
      throw CustomerInput.invalid(field, FieldErrorCode.TOO_LONG, "검색어가 너무 깁니다.");
    }
    if (stripped.indexOf('\u0000') >= 0) {
      throw CustomerInput.invalid(field, FieldErrorCode.INVALID_FORMAT, "쓸 수 없는 문자가 있습니다.");
    }
    return stripped;
  }

  private static Position position(FilterRow row, ListSort sort) {
    return new Position(
        "c.created_at".equals(sort.column()) ? row.createdAt() : row.updatedAt(), row.id());
  }

  private static Position decode(String cursor, ListSort sort) {
    if (cursor == null || cursor.isBlank()) {
      return null;
    }
    Seek.Position position = SliceCursor.decode(cursor, sort);
    if (position.before()) {
      throw CustomerInput.invalid("cursor", FieldErrorCode.INVALID_FORMAT, "이동 위치가 올바르지 않습니다.");
    }
    return new Position((Instant) position.value(), position.id());
  }
}
