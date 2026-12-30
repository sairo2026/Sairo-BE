package com.sairo.be.domain.customer.service;

import com.sairo.be.domain.customer.dto.response.FieldSearchResponse;
import com.sairo.be.domain.customer.dto.response.FieldSearchResponse.ContractHit;
import com.sairo.be.domain.customer.dto.response.FieldSearchResponse.CustomerHit;
import com.sairo.be.domain.customer.dto.response.FieldSearchResponse.LinkedProperty;
import com.sairo.be.domain.customer.dto.response.FieldSearchResponse.PropertyHit;
import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.customer.repository.DemandMatchRepository;
import com.sairo.be.domain.customer.repository.DemandMatchRepository.FinalCustomer;
import com.sairo.be.domain.customer.repository.FieldSearchRepository;
import com.sairo.be.domain.customer.repository.FieldSearchRepository.PropertyRow;
import com.sairo.be.domain.property.mapper.PropertyMapper;
import com.sairo.be.domain.property.repository.PropertyReadRepository;
import com.sairo.be.domain.property.repository.PropertyReadRepository.CoverPhotoRow;
import com.sairo.be.domain.property.repository.UnitSpelling;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.RateLimitRule;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
public class FieldSearchService {

  static final int LIMIT = 10;
  static final int LINKS = 4;
  private static final RateLimitRule RATE =
      RateLimitRule.of("FIELD_SEARCH_MEMBER", 120, Duration.ofMinutes(1));

  private record Matches(List<FinalCustomer> customers, boolean more) {}

  private record Cards(Map<Long, PropertyRow> rows, Map<Long, CoverPhotoRow> covers) {}

  private record Linked(
      List<FinalCustomer> customers, Map<Long, List<LinkedProperty>> properties) {}

  private final PropertyReadRepository propertyRepository;
  private final CustomerReadRepository customerRepository;
  private final FieldSearchRepository searchRepository;
  private final DemandMatchRepository matchRepository;
  private final LinkedPeople linkedPeople;
  private final RequestRateLimiter rateLimiter;
  private final Clock clock;
  private final TimedReads timedReads;
  private final long timeoutMillis;

  public FieldSearchService(
      PropertyReadRepository propertyRepository,
      CustomerReadRepository customerRepository,
      FieldSearchRepository searchRepository,
      DemandMatchRepository matchRepository,
      LinkedPeople linkedPeople,
      RequestRateLimiter rateLimiter,
      Clock clock,
      TimedReads timedReads,
      @Value("${sairo.field-search.timeout-millis:3000}") long timeoutMillis) {
    this.propertyRepository = propertyRepository;
    this.customerRepository = customerRepository;
    this.searchRepository = searchRepository;
    this.matchRepository = matchRepository;
    this.linkedPeople = linkedPeople;
    this.rateLimiter = rateLimiter;
    this.clock = clock;
    this.timedReads = timedReads;
    this.timeoutMillis = timeoutMillis;
  }

  public FieldSearchResponse search(StaffPrincipal principal, String raw) {
    FieldSearchQuery query = FieldSearchQuery.parse(raw);
    rateLimiter.hit(RATE, String.valueOf(principal.membershipId()));
    long officeId = principal.officeId();
    LocalDate today = TimeRules.displayDate(clock.instant());
    long began = System.nanoTime();
    long budget = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    long propertiesUntil = began + budget / 2;
    long customersUntil = began + budget * 17 / 20;
    boolean incomplete = false;

    List<Supplier<List<Long>>> steps = new ArrayList<>();
    steps.add(() -> propertiesByText(officeId, query));
    if (query.needsWordSearch()) {
      steps.add(query.unit() == null ? 1 : 0, () -> propertiesByWords(officeId, query));
    }
    boolean shared = query.shortNumber();
    long until = shared ? began + budget / 4 : propertiesUntil;
    List<List<Long>> hits = new ArrayList<>();
    for (var step : steps) {
      if (shared || hits.isEmpty() || hits.getFirst().size() <= LIMIT) {
        var hit = read(until, step);
        incomplete |= hit.isEmpty();
        hit.ifPresent(hits::add);
      }
      until = propertiesUntil;
    }
    Set<Long> found = new LinkedHashSet<>();
    if (shared) {
      hits.forEach(hit -> hit.stream().limit(LIMIT / 2).forEach(found::add));
    }
    hits.forEach(found::addAll);
    var matched = read(customersUntil, () -> customers(officeId, query));
    incomplete |= matched.isEmpty();
    var matches = matched.orElse(new Matches(List.of(), false));

    long detailsUntil = Math.max(began + budget, System.nanoTime() + budget / 10);
    List<Long> first = found.stream().limit(LIMIT).toList();
    var cards =
        read(
            detailsUntil,
            () ->
                new Cards(
                    searchRepository.findProperties(officeId, first),
                    propertyRepository.findCoverPhotos(first)));
    var rows = cards.map(Cards::rows).orElse(Map.of());
    List<Long> ids = first.stream().filter(rows::containsKey).toList();
    var people = read(detailsUntil, () -> linkedPeople.of(officeId, ids, today, LINKS));
    var links = read(detailsUntil, () -> links(officeId, matches.customers(), today));
    var contracts = read(detailsUntil, () -> contracts(principal, ids, query));
    var linked = links.orElse(new Linked(matches.customers(), Map.of()));
    Set<Long> shown = new HashSet<>(ids);
    linked.properties().values().stream()
        .flatMap(List::stream)
        .map(LinkedProperty::propertyId)
        .forEach(shown::add);
    var listed =
        read(
            Math.max(detailsUntil, System.nanoTime() + budget / 10),
            () -> searchRepository.findListed(officeId, shown));
    Set<Long> alive = listed.orElse(Set.of());
    List<Long> listedIds = ids.stream().filter(alive::contains).toList();
    incomplete |= cards.isEmpty() || people.isEmpty() || links.isEmpty() || contracts.isEmpty();
    incomplete |= !alive.containsAll(shown);
    List<ContractHit> listedContracts =
        contracts.orElse(List.of()).stream()
            .filter(hit -> !ids.contains(hit.propertyId()) || alive.contains(hit.propertyId()))
            .toList();
    boolean moreProperties = found.size() > LIMIT;
    boolean moreContracts = listedContracts.size() > LIMIT;
    incomplete |= moreProperties;
    return new FieldSearchResponse(
        propertyHits(
            listedIds, cards.orElse(new Cards(Map.of(), Map.of())), people.orElse(Map.of())),
        moreProperties,
        customerHits(linked.customers(), linked.properties(), alive),
        matches.more(),
        incomplete,
        listedContracts.stream().limit(LIMIT).toList(),
        moreContracts);
  }

  private List<ContractHit> contracts(
      StaffPrincipal principal, List<Long> propertyIds, FieldSearchQuery query) {
    var nameAndDigits = query.nameAndLastDigits();
    String name = null;
    String phone = null;
    if (nameAndDigits != null) {
      name = nameAndDigits.name();
      phone = "%" + nameAndDigits.digits();
    } else if (query.lastDigitsOnly()) {
      phone = "%" + query.digits();
    } else if (query.partialPhone()) {
      phone = "%" + query.digits() + "%";
    } else if (query.searchesPeopleByText()) {
      name = query.text();
    }
    return searchRepository
        .findContracts(
            principal.officeId(), principal.membershipId(), propertyIds, name, phone, LIMIT + 1)
        .stream()
        .map(
            row ->
                new ContractHit(
                    row.contractId(),
                    row.propertyId(),
                    row.propertyName(),
                    row.addressDetail(),
                    row.dealType(),
                    row.contractStatus(),
                    row.signedDate(),
                    row.leaseEndDate(),
                    row.assigned(),
                    row.sellerLandlordName(),
                    row.buyerTenantName()))
        .toList();
  }

  private <T> Optional<T> read(long until, Supplier<T> search) {
    long left = TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime());
    return left < 1 ? Optional.empty() : timedReads.within(left, search);
  }

  private List<Long> propertiesByText(long officeId, FieldSearchQuery query) {
    if (query.partialPhone()) {
      return List.of();
    }
    FieldSearchQuery.Unit unit = query.unit();
    var rows =
        unit != null && unit.explicit()
            ? propertyRepository.findUnitKeywordSlice(
                officeId, query.text(), UnitSpelling.pattern(unit.dong(), unit.ho()), LIMIT + 1)
            : propertyRepository.findKeywordSlice(
                officeId,
                new PropertyReadRepository.ListFilter(
                    query.text(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    false,
                    null,
                    null),
                LIMIT + 1,
                0);
    return rows.stream().map(PropertyReadRepository.ListRow::propertyId).toList();
  }

  private List<Long> propertiesByWords(long officeId, FieldSearchQuery query) {
    FieldSearchQuery.Unit unit = query.unit();
    return searchRepository.findByWordsAndUnit(
        officeId,
        query.words(),
        unit == null ? null : unit.dong(),
        unit == null ? null : unit.ho(),
        LIMIT + 1);
  }

  private static List<PropertyHit> propertyHits(
      List<Long> ids, Cards cards, Map<Long, LinkedPeople.People> people) {
    return ids.stream()
        .map(cards.rows()::get)
        .filter(Objects::nonNull)
        .map(
            row ->
                new PropertyHit(
                    row.propertyId(),
                    row.name(),
                    row.address(),
                    row.addressDetail(),
                    row.buildingName(),
                    row.registrationStage(),
                    row.exclusiveArea(),
                    PropertyMapper.coverPhoto(cards.covers().get(row.propertyId())),
                    people.getOrDefault(row.propertyId(), LinkedPeople.People.NONE).people(),
                    people.getOrDefault(row.propertyId(), LinkedPeople.People.NONE).more()))
        .toList();
  }

  private Matches customers(long officeId, FieldSearchQuery query) {
    List<Long> found = customerIds(officeId, query);
    var finals = matchRepository.findActiveFinalCustomers(officeId, found);
    return new Matches(
        found.stream().limit(LIMIT).map(finals::get).filter(Objects::nonNull).distinct().toList(),
        found.size() > LIMIT);
  }

  private List<Long> customerIds(long officeId, FieldSearchQuery query) {
    var nameAndDigits = query.nameAndLastDigits();
    if (query.lastDigitsOnly()) {
      return searchRepository.findByLastDigits(officeId, query.digits(), null, LIMIT + 1);
    }
    if (nameAndDigits != null) {
      return searchRepository.findByLastDigits(
          officeId, nameAndDigits.digits(), nameAndDigits.name(), LIMIT + 1);
    }
    if (!query.partialPhone() && !query.searchesPeopleByText()) {
      return List.of();
    }
    return customerRepository
        .findKeywordSlice(
            officeId,
            new CustomerReadRepository.ListFilter(
                query.partialPhone() ? query.digits() : query.text(), null, false, null),
            LIMIT + 1,
            0)
        .stream()
        .map(CustomerReadRepository.ListRow::customerId)
        .toList();
  }

  private Linked links(long officeId, List<FinalCustomer> found, LocalDate today) {
    var active =
        matchRepository.findActiveFinalCustomers(
            officeId, found.stream().map(FinalCustomer::customerId).toList());
    var customers =
        found.stream()
            .map(customer -> active.get(customer.customerId()))
            .filter(Objects::nonNull)
            .distinct()
            .toList();
    return new Linked(
        customers,
        searchRepository
            .findLinkedProperties(
                officeId,
                customers.stream().map(FinalCustomer::customerId).toList(),
                today,
                LINKS + 1)
            .stream()
            .collect(
                Collectors.groupingBy(
                    FieldSearchRepository.PropertyLink::customerId,
                    Collectors.mapping(
                        link ->
                            new LinkedProperty(
                                link.propertyId(), link.name(), link.addressDetail(), link.role()),
                        Collectors.toList()))));
  }

  private static List<CustomerHit> customerHits(
      List<FinalCustomer> customers, Map<Long, List<LinkedProperty>> links, Set<Long> alive) {
    return customers.stream()
        .map(
            customer -> {
              var listed =
                  links.getOrDefault(customer.customerId(), List.of()).stream()
                      .filter(link -> alive.contains(link.propertyId()))
                      .toList();
              return new CustomerHit(
                  customer.customerId(),
                  customer.name(),
                  customer.phone(),
                  listed.stream().limit(LINKS).toList(),
                  listed.size() > LINKS);
            })
        .toList();
  }
}
