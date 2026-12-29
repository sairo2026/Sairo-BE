package com.sairo.be.domain.customer.service;

import com.sairo.be.domain.customer.dto.response.FieldSearchResponse;
import com.sairo.be.domain.customer.dto.response.FieldSearchResponse.CustomerHit;
import com.sairo.be.domain.customer.dto.response.FieldSearchResponse.LinkedProperty;
import com.sairo.be.domain.customer.dto.response.FieldSearchResponse.PropertyHit;
import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.customer.repository.DemandMatchRepository;
import com.sairo.be.domain.customer.repository.FieldSearchRepository;
import com.sairo.be.domain.property.mapper.PropertyMapper;
import com.sairo.be.domain.property.repository.PropertyReadRepository;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.RateLimitRule;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.TimeRules;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Service
public class FieldSearchService {

  static final int LIMIT = 10;
  static final int LINKS = 4;
  private static final RateLimitRule RATE =
      RateLimitRule.of("FIELD_SEARCH_MEMBER", 120, Duration.ofMinutes(1));

  private record Hits<T>(List<T> items, boolean more, boolean incomplete) {}

  private final PropertyReadRepository propertyRepository;
  private final CustomerReadRepository customerRepository;
  private final FieldSearchRepository searchRepository;
  private final DemandMatchRepository matchRepository;
  private final LinkedPeople linkedPeople;
  private final RequestRateLimiter rateLimiter;
  private final Clock clock;
  private final TransactionTemplate reads;
  private final long timeoutMillis;

  public FieldSearchService(
      PropertyReadRepository propertyRepository,
      CustomerReadRepository customerRepository,
      FieldSearchRepository searchRepository,
      DemandMatchRepository matchRepository,
      LinkedPeople linkedPeople,
      RequestRateLimiter rateLimiter,
      Clock clock,
      PlatformTransactionManager transactions,
      @Value("${sairo.field-search.timeout-millis:3000}") long timeoutMillis) {
    this.propertyRepository = propertyRepository;
    this.customerRepository = customerRepository;
    this.searchRepository = searchRepository;
    this.matchRepository = matchRepository;
    this.linkedPeople = linkedPeople;
    this.rateLimiter = rateLimiter;
    this.clock = clock;
    this.reads = new TransactionTemplate(transactions);
    this.reads.setReadOnly(true);
    this.timeoutMillis = timeoutMillis;
  }

  public FieldSearchResponse search(StaffPrincipal principal, String raw) {
    FieldSearchQuery query = FieldSearchQuery.parse(raw);
    rateLimiter.hit(RATE, String.valueOf(principal.membershipId()));
    long officeId = principal.officeId();
    LocalDate today = TimeRules.displayDate(clock.instant());
    List<Supplier<Hits<Long>>> steps = new ArrayList<>();
    steps.add(() -> propertiesByText(officeId, query));
    if (query.needsWordSearch()) {
      steps.add(query.unit() == null ? 1 : 0, () -> propertiesByWords(officeId, query));
    }
    Set<Long> found = new LinkedHashSet<>();
    boolean incomplete = false;
    for (var step : steps) {
      if (found.size() <= LIMIT) {
        Hits<Long> hits = read(step);
        found.addAll(hits.items());
        incomplete |= hits.incomplete();
      }
    }
    Hits<PropertyHit> properties = read(() -> propertyHits(officeId, found, today));
    Hits<CustomerHit> customers = read(() -> customers(officeId, query, today));
    return new FieldSearchResponse(
        properties.items(),
        properties.more(),
        customers.items(),
        customers.more(),
        incomplete || properties.incomplete() || customers.incomplete());
  }

  private <T> Hits<T> read(Supplier<Hits<T>> search) {
    try {
      return reads.execute(
          status -> {
            searchRepository.limitTime(timeoutMillis);
            return search.get();
          });
    } catch (RuntimeException failure) {
      if (timedOut(failure)) {
        return new Hits<>(List.of(), false, true);
      }
      throw failure;
    }
  }

  private static boolean timedOut(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && "57014".equals(sql.getSQLState())) {
        return true;
      }
    }
    return false;
  }

  private Hits<Long> propertiesByText(long officeId, FieldSearchQuery query) {
    if (query.partialPhone()) {
      return new Hits<>(List.of(), false, false);
    }
    return new Hits<>(
        propertyRepository
            .findKeywordSlice(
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
                0)
            .stream()
            .map(PropertyReadRepository.ListRow::propertyId)
            .toList(),
        false,
        false);
  }

  private Hits<Long> propertiesByWords(long officeId, FieldSearchQuery query) {
    FieldSearchQuery.Unit unit = query.unit();
    return new Hits<>(
        searchRepository.findByWordsAndUnit(
            officeId,
            query.words(),
            unit == null ? null : unit.dong(),
            unit == null ? null : unit.ho(),
            LIMIT + 1),
        false,
        false);
  }

  private Hits<PropertyHit> propertyHits(long officeId, Set<Long> found, LocalDate today) {
    List<Long> ids = found.stream().limit(LIMIT).toList();
    Map<Long, FieldSearchRepository.PropertyRow> rows =
        searchRepository.findProperties(officeId, ids);
    var covers = propertyRepository.findCoverPhotos(ids);
    var people = linkedPeople.of(officeId, ids, today, LINKS);
    return new Hits<>(
        ids.stream()
            .map(rows::get)
            .filter(Objects::nonNull)
            .map(
                row ->
                    new PropertyHit(
                        row.propertyId(),
                        row.name(),
                        row.address(),
                        row.addressDetail(),
                        row.registrationStage(),
                        row.exclusiveArea(),
                        PropertyMapper.coverPhoto(covers.get(row.propertyId())),
                        people.getOrDefault(row.propertyId(), List.of())))
            .toList(),
        found.size() > LIMIT,
        false);
  }

  private Hits<CustomerHit> customers(long officeId, FieldSearchQuery query, LocalDate today) {
    List<Long> found = new ArrayList<>();
    var nameAndDigits = query.nameAndLastDigits();
    if (query.lastDigitsOnly()) {
      found.addAll(searchRepository.findByLastDigits(officeId, query.digits(), null, LIMIT + 1));
    } else if (nameAndDigits != null) {
      found.addAll(
          searchRepository.findByLastDigits(
              officeId, nameAndDigits.digits(), nameAndDigits.name(), LIMIT + 1));
    } else if (query.partialPhone() || query.searchesPeopleByText()) {
      customerRepository
          .findKeywordSlice(
              officeId,
              new CustomerReadRepository.ListFilter(
                  query.partialPhone() ? query.digits() : query.text(), null, false, null),
              LIMIT + 1,
              0)
          .forEach(row -> found.add(row.customerId()));
    }
    var finals = matchRepository.findActiveFinalCustomers(officeId, found);
    var customers =
        found.stream().limit(LIMIT).map(finals::get).filter(Objects::nonNull).distinct().toList();
    Map<Long, List<LinkedProperty>> linked =
        searchRepository
            .findLinkedProperties(
                officeId,
                customers.stream().map(DemandMatchRepository.FinalCustomer::customerId).toList(),
                today,
                LINKS)
            .stream()
            .collect(
                Collectors.groupingBy(
                    FieldSearchRepository.PropertyLink::customerId,
                    Collectors.mapping(
                        link ->
                            new LinkedProperty(
                                link.propertyId(), link.name(), link.addressDetail(), link.role()),
                        Collectors.toList())));
    return new Hits<>(
        customers.stream()
            .map(
                customer ->
                    new CustomerHit(
                        customer.customerId(),
                        customer.name(),
                        customer.phone(),
                        linked.getOrDefault(customer.customerId(), List.of()).stream()
                            .limit(LINKS)
                            .toList()))
            .toList(),
        found.size() > LIMIT,
        false);
  }
}
