package com.sairo.be.domain.customer.service;

import com.sairo.be.domain.customer.dto.response.CandidatePropertyResponse;
import com.sairo.be.domain.customer.dto.response.CustomerAssistantViewResponse;
import com.sairo.be.domain.customer.dto.response.CustomerDetailResponse;
import com.sairo.be.domain.customer.dto.response.CustomerListItemResponse;
import com.sairo.be.domain.customer.dto.response.CustomerListSliceResponse;
import com.sairo.be.domain.customer.dto.response.DuplicateCustomerCheckResponse;
import com.sairo.be.domain.customer.entity.Customer;
import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.customer.repository.ScopedCustomerRepository;
import com.sairo.be.global.countjob.CountJobKeys;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.AssistantAssignments;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.security.scope.RecordScope.Target;
import com.sairo.be.global.support.BoundedCount;
import com.sairo.be.global.support.CappedPageResponse;
import com.sairo.be.global.support.InputRules;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageTotals;
import com.sairo.be.global.support.SharedTaskVisibility;
import com.sairo.be.global.support.SliceNavigation;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.VersionedId;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
@Transactional(readOnly = true)
public class CustomerQueryService {

  private static final Set<String> ROLES = Set.of("DEMAND", "OWNER", "OCCUPANT", "OTHER");

  private final CustomerGuard guard;
  private final CustomerReadRepository readRepository;
  private final CustomerDetailAssembler assembler;
  private final AssistantAssignments assistantAssignments;
  private final ScopedCustomerRepository scopedRepository;
  private final RecordScope recordScope;
  private final Clock clock;

  public CustomerQueryService(
      CustomerGuard guard,
      CustomerReadRepository readRepository,
      CustomerDetailAssembler assembler,
      AssistantAssignments assistantAssignments,
      ScopedCustomerRepository scopedRepository,
      RecordScope recordScope,
      Clock clock) {
    this.guard = guard;
    this.readRepository = readRepository;
    this.assembler = assembler;
    this.assistantAssignments = assistantAssignments;
    this.scopedRepository = scopedRepository;
    this.recordScope = recordScope;
    this.clock = clock;
  }

  private static final Map<String, String> SORT_COLUMNS =
      Map.of("updatedAt", "c.updated_at", "name", "c.name", "createdAt", "c.created_at");

  public CappedPageResponse<CustomerListItemResponse> list(
      StaffPrincipal principal,
      String keyword,
      String role,
      Boolean archived,
      String sort,
      PageQuery page) {
    var filter = listFilter(keyword, role, archived, sort);
    long officeId = principal.officeId();
    long offset = (long) page.page() * page.size();
    int fetch = page.size() + 1;
    Long member = recordScope.member(principal);
    CustomerReadRepository.CustomerPage result;
    if (member != null) {
      readRepository.useCustomPlans();
      result =
          new CustomerReadRepository.CustomerPage(
              scopedRepository.rows(officeId, member, filter, null, fetch, offset),
              scopedRepository.count(officeId, member, filter, BoundedCount.MAX_LIMIT));
    } else if (filter.keyword() == null) {
      readRepository.useCustomPlans();
      result =
          new CustomerReadRepository.CustomerPage(
              readRepository.findListRows(
                  officeId, filter, TimeRules.displayDate(clock.instant()), fetch, offset),
              readRepository.countListBounded(officeId, filter, BoundedCount.MAX_LIMIT));
    } else {
      readRepository.useKeywordListPlans();
      result = readRepository.findKeywordPageBounded(officeId, filter, fetch, offset);
    }
    var totals = PageTotals.resolve(result.total(), result.rows().size(), page.size(), offset);
    var rows = result.rows().subList(0, Math.min(result.rows().size(), page.size()));
    return CappedPageResponse.of(
        listItems(principal, rows, member), page.page(), page.size(), totals);
  }

  public CustomerListSliceResponse slice(
      StaffPrincipal principal,
      String keyword,
      String role,
      Boolean archived,
      String sort,
      PageQuery page,
      String cursor,
      String edge,
      Integer requestedPage) {
    var filter = listFilter(keyword, role, archived, sort);
    long officeId = principal.officeId();
    long offset = (long) page.page() * page.size();
    var navigation = SliceNavigation.of(requestedPage, cursor, edge, filter.sort(), "c.updated_at");
    readRepository.useCustomPlans();
    Long member = recordScope.member(principal);
    List<CustomerReadRepository.ListRow> rows;
    if (member != null) {
      rows =
          scopedRepository.rows(
              officeId,
              member,
              filter,
              navigation.seekMode() ? navigation.seek() : null,
              page.size() + 1,
              navigation.seekMode() ? 0 : offset);
    } else if (navigation.seekMode()) {
      rows =
          readRepository.findSeekRows(
              officeId,
              filter,
              TimeRules.displayDate(clock.instant()),
              page.size() + 1,
              navigation.seek());
    } else {
      rows =
          filter.keyword() != null && "OTHER".equals(filter.role())
              ? readRepository.findOtherRoleKeywordSlice(officeId, filter, page.size() + 1, offset)
              : filter.keyword() != null
                  ? readRepository.findKeywordSlice(officeId, filter, page.size() + 1, offset)
                  : readRepository.findListRows(
                      officeId,
                      filter,
                      TimeRules.displayDate(clock.instant()),
                      page.size() + 1,
                      offset);
    }
    var result =
        navigation.finish(
            rows,
            page.size(),
            row ->
                SliceNavigation.key(
                    navigation.effective(), row.updatedAt(), row.createdAt(), row.name()),
            CustomerReadRepository.ListRow::customerId,
            page.page());
    return new CustomerListSliceResponse(
        listItems(principal, result.rows(), member),
        page.page(),
        page.size(),
        result.hasNext(),
        result.nextCursor(),
        result.prevCursor(),
        result.hasPrevious());
  }

  public long countForJob(
      StaffPrincipal principal,
      String keyword,
      String role,
      Boolean archived,
      String marker,
      long timeoutMillis) {
    var filter = listFilter(keyword, role, archived, null);
    readRepository.prepareJobCount(timeoutMillis, marker);
    return readRepository.countList(principal.officeId(), filter);
  }

  public BoundedCount countBounded(
      StaffPrincipal principal, String keyword, String role, Boolean archived, int limit) {
    var filter = listFilter(keyword, role, archived, null);
    readRepository.useCustomPlans();
    Long member = recordScope.member(principal);
    if (member != null) {
      return BoundedCount.ofProbe(
          scopedRepository.count(principal.officeId(), member, filter, limit), limit);
    }
    return BoundedCount.ofProbe(
        readRepository.countListBounded(principal.officeId(), filter, limit), limit);
  }

  public List<VersionedId> bulkTargets(
      long officeId, String keyword, String role, Boolean archived, int limit) {
    var filter = listFilter(keyword, role, archived, null);
    readRepository.useCustomPlans();
    return readRepository.findTargets(officeId, filter, limit);
  }

  public static String countJobCondition(String keyword, String role, Boolean archived) {
    var filter = listFilter(keyword, role, archived, null);
    return CountJobKeys.part(filter.keyword())
        + "|"
        + CountJobKeys.part(filter.role())
        + "|"
        + filter.archived();
  }

  private static CustomerReadRepository.ListFilter listFilter(
      String keyword, String role, Boolean archived, String sort) {
    String normalizedKeyword = keyword == null ? null : keyword.strip();
    if (normalizedKeyword != null && normalizedKeyword.isEmpty()) {
      normalizedKeyword = null;
    }
    if (normalizedKeyword != null && InputRules.length(normalizedKeyword) > InputRules.NAME_MAX) {
      throw CustomerInput.invalid("keyword", FieldErrorCode.TOO_LONG, "검색어가 너무 깁니다.");
    }
    if (role != null && !ROLES.contains(role)) {
      throw CustomerInput.invalid("role", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
    }
    return new CustomerReadRepository.ListFilter(
        normalizedKeyword, role, Boolean.TRUE.equals(archived), ListSort.parse(sort, SORT_COLUMNS));
  }

  private List<CustomerListItemResponse> listItems(
      StaffPrincipal principal, List<CustomerReadRepository.ListRow> rows, Long visibleTo) {
    long officeId = principal.officeId();
    List<Long> ids = rows.stream().map(CustomerReadRepository.ListRow::customerId).toList();
    Map<Long, CustomerReadRepository.RoleFlags> roles = readRepository.findRoles(officeId, ids);
    Map<Long, CustomerReadRepository.ContactDates> contacts =
        readRepository.findContactDates(
            officeId, ids, SharedTaskVisibility.viewer(principal), visibleTo);
    return rows.stream()
        .map(
            row ->
                new CustomerListItemResponse(
                    row.customerId(),
                    row.name(),
                    row.corporation(),
                    row.phone(),
                    CustomerDetailAssembler.rolesOf(roles.get(row.customerId())),
                    TimeRules.toDisplayOffset(row.deletedAt()),
                    TimeRules.toDisplayOffset(row.updatedAt()),
                    row.officeId(),
                    TimeRules.toDisplayOffset(row.createdAt()),
                    row.version(),
                    TimeRules.toDisplayOffset(contacts.get(row.customerId()).lastContactAt()),
                    contacts.get(row.customerId()).nextContactOn()))
        .toList();
  }

  public CustomerDetailResponse detail(StaffPrincipal principal, Long customerId) {
    Customer customer = guard.find(principal.officeId(), customerId);
    return assembler.assemble(principal, customer);
  }

  public DuplicateCustomerCheckResponse duplicateCandidates(
      StaffPrincipal principal, String name, String phone, Long excludeCustomerId) {
    return duplicateCandidates(principal, name, phone, excludeCustomerId, null);
  }

  public DuplicateCustomerCheckResponse duplicateCandidates(
      StaffPrincipal principal,
      String name,
      String phone,
      Long excludeCustomerId,
      PageQuery pageQuery) {
    String normalizedName = InputRules.requireText("name", name, 1, InputRules.NAME_MAX);
    String normalizedPhone = InputRules.requireText("phone", phone, 1, 30);
    recordScope.countDuplicateCheck(principal);
    List<CustomerReadRepository.DuplicateRow> found =
        readRepository
            .findDuplicates(principal.officeId(), normalizedName, normalizedPhone)
            .stream()
            .filter(row -> excludeCustomerId == null || row.customerId() != excludeCustomerId)
            .toList();
    Set<Long> visible =
        recordScope.visible(
            principal,
            Target.CUSTOMER,
            found.stream().map(CustomerReadRepository.DuplicateRow::customerId).toList());
    List<CustomerReadRepository.DuplicateRow> matched =
        found.stream().filter(row -> visible.contains(row.customerId())).toList();
    Boolean overlap = recordScope.member(principal) == null ? null : matched.size() < found.size();
    List<CustomerReadRepository.DuplicateRow> rows = matched;
    if (pageQuery != null) {
      long from = Math.min((long) pageQuery.page() * pageQuery.size(), matched.size());
      long to = Math.min(from + pageQuery.size(), matched.size());
      rows = matched.subList((int) from, (int) to);
    }
    Map<Long, CustomerReadRepository.RoleFlags> roles =
        readRepository.findRoles(
            principal.officeId(),
            rows.stream().map(CustomerReadRepository.DuplicateRow::customerId).toList());
    List<DuplicateCustomerCheckResponse.Item> items =
        rows.stream()
            .map(
                row ->
                    new DuplicateCustomerCheckResponse.Item(
                        row.customerId(),
                        row.name(),
                        row.corporation(),
                        row.phone(),
                        CustomerDetailAssembler.rolesOf(roles.get(row.customerId())),
                        TimeRules.toDisplayOffset(row.deletedAt()),
                        row.managingMembershipId()))
            .toList();
    if (pageQuery == null) {
      return DuplicateCustomerCheckResponse.of(items, overlap);
    }
    long offset = (long) pageQuery.page() * pageQuery.size();
    return new DuplicateCustomerCheckResponse(
        items,
        pageQuery.page(),
        pageQuery.size(),
        (long) matched.size(),
        offset + items.size() < matched.size(),
        overlap,
        Boolean.TRUE.equals(overlap) ? RecordScope.OVERLAP_MESSAGE : null);
  }

  public CustomerAssistantViewResponse assistantView(StaffPrincipal principal, Long customerId) {
    Customer customer = guard.find(principal.officeId(), customerId);
    if (principal.role() == StaffRole.DEPUTY
        && !assistantAssignments.isAssignedCustomer(
            principal.officeId(), principal.membershipId(), customerId)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    return new CustomerAssistantViewResponse(
        customer.getId(), customer.getName(), customer.getPhone());
  }

  public CandidatePropertyResponse candidateProperties(StaffPrincipal principal, Long conditionId) {
    CustomerReadRepository.ConditionRow condition =
        readRepository
            .findCondition(conditionId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    guard.find(principal.officeId(), condition.customerId());
    if (condition.endedAt() != null) {
      return new CandidatePropertyResponse(List.of());
    }
    List<String> regions =
        readRepository.findRegions(List.of(conditionId)).stream()
            .map(CustomerReadRepository.RegionRow::regionName)
            .toList();
    return new CandidatePropertyResponse(
        candidateRows(principal, condition, regions).stream()
            .map(
                row ->
                    new CandidatePropertyResponse.Item(
                        row.propertyId(),
                        row.name(),
                        row.dealType(),
                        row.depositAmount(),
                        row.salePrice(),
                        row.monthlyRentAmount()))
            .toList());
  }

  private List<CustomerReadRepository.CandidateRow> candidateRows(
      StaffPrincipal principal,
      CustomerReadRepository.ConditionRow condition,
      List<String> regions) {
    return readRepository.findCandidateProperties(
        principal.officeId(), condition, regions, recordScope.member(principal));
  }
}
