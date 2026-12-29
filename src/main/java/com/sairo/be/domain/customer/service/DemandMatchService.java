package com.sairo.be.domain.customer.service;

import com.sairo.be.domain.customer.dto.response.MatchingCustomerSliceResponse;
import com.sairo.be.domain.customer.dto.response.MatchingCustomerSliceResponse.UnavailableReason;
import com.sairo.be.domain.customer.dto.response.MatchingPropertySliceResponse;
import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.customer.repository.CustomerReadRepository.ConditionRow;
import com.sairo.be.domain.customer.repository.DemandMatchRepository;
import com.sairo.be.domain.customer.repository.DemandMatchRepository.DemandRow;
import com.sairo.be.domain.customer.repository.DemandMatchRepository.FinalCustomer;
import com.sairo.be.domain.customer.repository.DemandMatchRepository.PropertyKey;
import com.sairo.be.domain.customer.repository.DemandMatchRepository.PropertyRow;
import com.sairo.be.domain.property.entity.Property;
import com.sairo.be.domain.property.entity.RegistrationStage;
import com.sairo.be.domain.property.mapper.PropertyMapper;
import com.sairo.be.domain.property.repository.PropertyReadRepository;
import com.sairo.be.domain.property.repository.PropertyRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.SliceCursor;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
public class DemandMatchService {

  private static final ListSort PROPERTY_ORDER = new ListSort("p.updated_at", true);
  private static final ListSort CONDITION_ORDER = new ListSort("d.id", true);

  private final DemandMatchRepository matchRepository;
  private final CustomerReadRepository customerReadRepository;
  private final PropertyRepository propertyRepository;
  private final PropertyReadRepository propertyReadRepository;
  private final CustomerGuard guard;
  private final TimedReads timedReads;

  public DemandMatchService(
      DemandMatchRepository matchRepository,
      CustomerReadRepository customerReadRepository,
      PropertyRepository propertyRepository,
      PropertyReadRepository propertyReadRepository,
      CustomerGuard guard,
      TimedReads timedReads) {
    this.matchRepository = matchRepository;
    this.customerReadRepository = customerReadRepository;
    this.propertyRepository = propertyRepository;
    this.propertyReadRepository = propertyReadRepository;
    this.guard = guard;
    this.timedReads = timedReads;
  }

  public MatchingPropertySliceResponse properties(
      StaffPrincipal principal, Long conditionId, Integer size, String cursor) {
    int pageSize = PageQuery.of(null, size).size();
    PropertyKey start =
        cursor == null
            ? null
            : position(cursor, PROPERTY_ORDER, (at, id) -> new PropertyKey(at, id));
    return timedReads.require(
        budget -> properties(principal, conditionId, pageSize, start, budget));
  }

  private MatchingPropertySliceResponse properties(
      StaffPrincipal principal,
      long conditionId,
      int pageSize,
      PropertyKey start,
      TimedReads.Budget budget) {
    long officeId = principal.officeId();
    ConditionRow condition =
        customerReadRepository
            .findCondition(conditionId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    guard.find(officeId, condition.customerId());
    long finalCustomerId = customerReadRepository.finalCustomerId(officeId, condition.customerId());
    if (!seesDemand(principal, guard.find(officeId, finalCustomerId).getManagingMembershipId())) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    if (condition.endedAt() != null) {
      return new MatchingPropertySliceResponse(List.of(), pageSize, false, null);
    }
    boolean hasRegions = !customerReadRepository.findRegions(List.of(conditionId)).isEmpty();
    var slice =
        MatchScan.collect(
            new MatchScan.Source<PropertyKey, PropertyRow>() {
              @Override
              public Optional<PropertyKey> windowEnd(PropertyKey after) {
                budget.limitNext();
                return matchRepository.propertyWindowEnd(officeId, after, MatchScan.WINDOW);
              }

              @Override
              public List<PropertyRow> rows(PropertyKey after, PropertyKey through, int limit) {
                return matchRepository.findProperties(officeId, condition, after, through, limit);
              }
            },
            start,
            pageSize,
            PropertyRow::key,
            rows -> rows.stream().map(row -> Map.entry(row, row)).toList(),
            budget::halfSpent);
    var covers =
        propertyReadRepository.findCoverPhotos(
            slice.items().stream().map(entry -> entry.getKey().propertyId()).toList());
    return new MatchingPropertySliceResponse(
        slice.items().stream()
            .map(Map.Entry::getKey)
            .map(
                row ->
                    new MatchingPropertySliceResponse.Item(
                        row.propertyId(),
                        row.name(),
                        row.address(),
                        row.addressDetail(),
                        row.categoryName(),
                        row.dealType(),
                        row.salePrice(),
                        row.depositAmount(),
                        row.monthlyRentAmount(),
                        row.exclusiveArea(),
                        row.supplyArea(),
                        row.moveInDate(),
                        row.moveInNegotiable(),
                        PropertyMapper.coverPhoto(covers.get(row.propertyId())),
                        DemandMatchRules.reasons(condition, hasRegions, row)))
            .toList(),
        pageSize,
        slice.hasNext(),
        slice.next() == null
            ? null
            : SliceCursor.encode(
                false, PROPERTY_ORDER, slice.next().updatedAt(), slice.next().propertyId()));
  }

  public MatchingCustomerSliceResponse customers(
      StaffPrincipal principal, Long propertyId, Integer size, String cursor) {
    int pageSize = PageQuery.of(null, size).size();
    Long start = cursor == null ? null : position(cursor, CONDITION_ORDER, (at, id) -> id);
    return timedReads.require(budget -> customers(principal, propertyId, pageSize, start, budget));
  }

  private MatchingCustomerSliceResponse customers(
      StaffPrincipal principal,
      long propertyId,
      int pageSize,
      Long start,
      TimedReads.Budget budget) {
    long officeId = principal.officeId();
    Property property =
        propertyRepository
            .findByIdAndOfficeId(propertyId, officeId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (property.isArchived()) {
      return unavailable(pageSize, UnavailableReason.ARCHIVED);
    }
    if (property.getRegistrationStage() != RegistrationStage.ACTIVE) {
      return unavailable(pageSize, UnavailableReason.DRAFT);
    }
    if (!matchRepository.hasOpenOffer(officeId, propertyId)) {
      return unavailable(pageSize, UnavailableReason.NO_OPEN_OFFER);
    }
    boolean withoutOffice = matchRepository.hasConditionsWithoutOffice();
    var slice =
        MatchScan.collect(
            new MatchScan.Source<Long, DemandRow>() {
              @Override
              public Optional<Long> windowEnd(Long after) {
                budget.limitNext();
                return matchRepository.conditionWindowEnd(
                    officeId, after, MatchScan.WINDOW, withoutOffice);
              }

              @Override
              public List<DemandRow> rows(Long after, Long through, int limit) {
                return matchRepository.findConditions(
                    officeId, propertyId, after, through, limit, withoutOffice);
              }
            },
            start,
            pageSize,
            row -> row.condition().conditionId(),
            rows -> shown(principal, propertyId, withFinalCustomers(officeId, rows)),
            budget::halfSpent);
    Map<Long, List<String>> regions =
        customerReadRepository
            .findRegions(
                slice.items().stream()
                    .filter(entry -> seesDemand(principal, entry.getValue()))
                    .map(entry -> entry.getKey().condition().conditionId())
                    .toList())
            .stream()
            .collect(
                Collectors.groupingBy(
                    CustomerReadRepository.RegionRow::conditionId,
                    Collectors.mapping(
                        CustomerReadRepository.RegionRow::regionName, Collectors.toList())));
    return new MatchingCustomerSliceResponse(
        slice.items().stream()
            .map(
                entry ->
                    seesDemand(principal, entry.getValue())
                        ? customerItem(
                            entry.getKey(),
                            entry.getValue(),
                            regions.getOrDefault(
                                entry.getKey().condition().conditionId(), List.of()))
                        : listedItem(entry.getValue()))
            .toList(),
        pageSize,
        slice.hasNext(),
        slice.next() == null
            ? null
            : SliceCursor.encode(false, CONDITION_ORDER, Instant.EPOCH, slice.next()),
        null);
  }

  private static boolean seesDemand(StaffPrincipal principal, long managingMembershipId) {
    return principal.role() == StaffRole.OWNER || principal.membershipId() == managingMembershipId;
  }

  private static boolean seesDemand(StaffPrincipal principal, FinalCustomer customer) {
    return seesDemand(principal, customer.managingMembershipId());
  }

  private List<Map.Entry<DemandRow, FinalCustomer>> shown(
      StaffPrincipal principal, long propertyId, List<Map.Entry<DemandRow, FinalCustomer>> rows) {
    Map<Long, Long> latest =
        matchRepository.findLatestMatches(
            principal.officeId(),
            propertyId,
            rows.stream()
                .map(Map.Entry::getValue)
                .filter(customer -> !seesDemand(principal, customer))
                .map(FinalCustomer::customerId)
                .distinct()
                .toList());
    return rows.stream()
        .filter(
            row ->
                seesDemand(principal, row.getValue())
                    || Objects.equals(
                        latest.get(row.getValue().customerId()),
                        row.getKey().condition().conditionId()))
        .toList();
  }

  private List<Map.Entry<DemandRow, FinalCustomer>> withFinalCustomers(
      long officeId, List<DemandRow> rows) {
    Map<Long, FinalCustomer> customers =
        matchRepository.findActiveFinalCustomers(
            officeId, rows.stream().map(row -> row.condition().customerId()).distinct().toList());
    return rows.stream()
        .filter(row -> customers.containsKey(row.condition().customerId()))
        .map(row -> Map.entry(row, customers.get(row.condition().customerId())))
        .toList();
  }

  private static MatchingCustomerSliceResponse.Item customerItem(
      DemandRow row, FinalCustomer customer, List<String> regions) {
    ConditionRow condition = row.condition();
    return new MatchingCustomerSliceResponse.Item(
        condition.conditionId(),
        customer.customerId(),
        customer.name(),
        customer.phone(),
        condition.dealType(),
        row.categoryName(),
        condition.priceMin(),
        condition.priceMax(),
        condition.depositMin(),
        condition.depositMax(),
        condition.rentMin(),
        condition.rentMax(),
        condition.areaMin(),
        condition.areaMax(),
        condition.moveInDate(),
        regions,
        DemandMatchRules.reasons(condition, !regions.isEmpty(), row.property()));
  }

  private static MatchingCustomerSliceResponse.Item listedItem(FinalCustomer customer) {
    return new MatchingCustomerSliceResponse.Item(
        null,
        customer.customerId(),
        customer.name(),
        customer.phone(),
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        List.of(),
        List.of());
  }

  private static MatchingCustomerSliceResponse unavailable(int size, UnavailableReason reason) {
    return new MatchingCustomerSliceResponse(List.of(), size, false, null, reason);
  }

  private static <K> K position(
      String cursor, ListSort sort, java.util.function.BiFunction<Instant, Long, K> key) {
    var position = SliceCursor.decode(cursor, sort);
    return key.apply((Instant) position.value(), position.id());
  }
}
