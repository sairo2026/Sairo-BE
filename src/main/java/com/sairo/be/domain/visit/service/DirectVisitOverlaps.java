package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.visit.dto.response.DirectVisitRecordResponses.VisitOverlap;
import com.sairo.be.domain.visit.repository.ScheduleBusyRepository;
import com.sairo.be.domain.visit.repository.ScheduleBusyRepository.BusyVisit;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.TimeRules;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class DirectVisitOverlaps {

  static final String MANAGER = "MANAGER";
  static final String CUSTOMER = "CUSTOMER";
  static final String PROPERTY = "PROPERTY";

  public record Span(Long propertyId, Instant from, Instant to) {

    boolean hits(BusyVisit visit) {
      return visit.startAt().isBefore(to) && visit.endAt().isAfter(from);
    }
  }

  private final ScheduleBusyRepository busyRepository;

  public DirectVisitOverlaps(ScheduleBusyRepository busyRepository) {
    this.busyRepository = busyRepository;
  }

  public List<VisitOverlap> ofRecord(
      StaffPrincipal principal, Long managerId, Collection<Long> customerIds, List<Span> spans) {
    return find(principal, managerId, customerIds, spans, true);
  }

  public List<VisitOverlap> ofCustomers(
      StaffPrincipal principal, Long managerId, Collection<Long> customerIds, List<Span> spans) {
    return customerIds.isEmpty() || spans.isEmpty()
        ? List.of()
        : find(principal, managerId, customerIds, spans, false);
  }

  private List<VisitOverlap> find(
      StaffPrincipal principal,
      Long managerId,
      Collection<Long> customerIds,
      List<Span> spans,
      boolean everyKind) {
    Instant from = spans.stream().map(Span::from).min(Comparator.naturalOrder()).orElseThrow();
    Instant to = spans.stream().map(Span::to).max(Comparator.naturalOrder()).orElseThrow();
    List<BusyVisit> managed = busyRepository.forManagerWithin(managerId, from, to);
    Map<Long, BusyVisit> visits = new LinkedHashMap<>();
    Map<Long, Set<String>> kinds = new LinkedHashMap<>();
    if (everyKind) {
      collect(managed, MANAGER, spans, false, visits, kinds);
    }
    collect(
        busyRepository.forCustomersWithin(groups(customerIds), from, to),
        CUSTOMER,
        spans,
        false,
        visits,
        kinds);
    if (everyKind) {
      collect(
          busyRepository.forPropertiesWithin(
              spans.stream().map(Span::propertyId).toList(), from, to),
          PROPERTY,
          spans,
          true,
          visits,
          kinds);
    }
    Set<Long> managedItems = new HashSet<>();
    managed.forEach(visit -> managedItems.add(visit.itemId()));
    return response(principal, managedItems, visits, kinds);
  }

  private Set<Long> groups(Collection<Long> customerIds) {
    Set<Long> group = new LinkedHashSet<>();
    customerIds.forEach(id -> group.addAll(busyRepository.customerGroup(id)));
    return group;
  }

  private static void collect(
      List<BusyVisit> busy,
      String kind,
      List<Span> spans,
      boolean sameProperty,
      Map<Long, BusyVisit> visits,
      Map<Long, Set<String>> kinds) {
    for (BusyVisit visit : busy) {
      boolean hit =
          spans.stream()
              .filter(span -> !sameProperty || span.propertyId().equals(visit.propertyId()))
              .anyMatch(span -> span.hits(visit));
      if (hit) {
        visits.putIfAbsent(visit.itemId(), visit);
        kinds.computeIfAbsent(visit.itemId(), id -> new LinkedHashSet<>()).add(kind);
      }
    }
  }

  private static List<VisitOverlap> response(
      StaffPrincipal principal,
      Set<Long> managedItems,
      Map<Long, BusyVisit> visits,
      Map<Long, Set<String>> kinds) {
    List<VisitOverlap> result = new ArrayList<>();
    visits.values().stream()
        .sorted(Comparator.comparing(BusyVisit::startAt).thenComparing(BusyVisit::itemId))
        .forEach(
            visit -> {
              Set<String> found = kinds.get(visit.itemId());
              boolean visible =
                  visit.officeId().equals(principal.officeId())
                      && (principal.role() != StaffRole.DEPUTY
                          || managedItems.contains(visit.itemId()));
              result.add(
                  new VisitOverlap(
                      List.copyOf(found),
                      visible || found.contains(PROPERTY) ? visit.propertyId() : null,
                      TimeRules.toDisplayOffset(visit.startAt()),
                      TimeRules.toDisplayOffset(visit.endAt()),
                      visible ? visit.coordinationId() : null,
                      visible ? visit.itemId() : null));
            });
    return result;
  }
}
