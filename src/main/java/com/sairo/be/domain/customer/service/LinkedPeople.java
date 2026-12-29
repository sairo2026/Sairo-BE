package com.sairo.be.domain.customer.service;

import com.sairo.be.domain.customer.dto.response.LinkedPersonResponse;
import com.sairo.be.domain.customer.repository.DemandMatchRepository;
import com.sairo.be.domain.customer.repository.FieldSearchRepository;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

  Map<Long, List<LinkedPersonResponse>> of(
      long officeId, Collection<Long> propertyIds, LocalDate today, int limit) {
    var links = searchRepository.findPeople(propertyIds, today, limit);
    var customers =
        matchRepository.findActiveFinalCustomers(
            officeId,
            links.stream().map(FieldSearchRepository.PersonLink::customerId).distinct().toList());
    Map<Long, List<LinkedPersonResponse>> people = new HashMap<>();
    for (var link : links) {
      var customer = customers.get(link.customerId());
      if (customer != null) {
        people
            .computeIfAbsent(link.propertyId(), id -> new ArrayList<>())
            .add(
                new LinkedPersonResponse(
                    customer.customerId(), customer.name(), customer.phone(), link.role()));
      }
    }
    return people;
  }
}
