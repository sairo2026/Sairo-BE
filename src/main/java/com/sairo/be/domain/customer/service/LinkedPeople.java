package com.sairo.be.domain.customer.service;

import com.sairo.be.domain.customer.dto.response.LinkedPersonResponse;
import com.sairo.be.domain.customer.repository.DemandMatchRepository;
import com.sairo.be.domain.customer.repository.FieldSearchRepository;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
class LinkedPeople {

  private final FieldSearchRepository searchRepository;
  private final DemandMatchRepository matchRepository;

  LinkedPeople(FieldSearchRepository searchRepository, DemandMatchRepository matchRepository) {
    this.searchRepository = searchRepository;
    this.matchRepository = matchRepository;
  }

  record People(List<LinkedPersonResponse> people, boolean more) {

    static final People NONE = new People(List.of(), false);
  }

  Map<Long, People> of(long officeId, Collection<Long> propertyIds, LocalDate today, int limit) {
    var links = searchRepository.findPeople(propertyIds, today, limit + 1);
    var customers =
        matchRepository.findActiveFinalCustomers(
            officeId,
            links.stream().map(FieldSearchRepository.PersonLink::customerId).distinct().toList());
    Map<Long, People> people = new HashMap<>();
    links.stream()
        .collect(Collectors.groupingBy(FieldSearchRepository.PersonLink::propertyId))
        .forEach(
            (propertyId, found) ->
                people.put(
                    propertyId,
                    new People(
                        found.stream()
                            .limit(limit)
                            .filter(link -> customers.containsKey(link.customerId()))
                            .map(link -> person(customers.get(link.customerId()), link.role()))
                            .toList(),
                        found.size() > limit)));
    return people;
  }

  private static LinkedPersonResponse person(
      DemandMatchRepository.FinalCustomer customer, String role) {
    return new LinkedPersonResponse(customer.customerId(), customer.name(), customer.phone(), role);
  }
}
