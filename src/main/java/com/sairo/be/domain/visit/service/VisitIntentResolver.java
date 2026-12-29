package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.visit.entity.InputSource;
import com.sairo.be.domain.visit.entity.VisitApproverCondition;
import com.sairo.be.domain.visit.entity.VisitCustomerLink;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository.ItemRow;
import com.sairo.be.domain.visit.repository.StaffCoordinationRepository;
import com.sairo.be.domain.visit.repository.StaffCoordinationRepository.AvailabilityRow;
import com.sairo.be.domain.visit.repository.StaffCoordinationRepository.ConfirmationRow;
import com.sairo.be.domain.visit.repository.VisitCustomerLinkRepository;
import com.sairo.be.domain.visit.repository.VisitCustomerTimeSlotRepository;
import com.sairo.be.domain.visit.service.VisitRequestChecker.Slot;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class VisitIntentResolver {

  public record CustomerTimes(List<Slot> slots, Instant respondedAt, boolean fromStaff) {

    boolean agreedAfter(Instant consentedAt) {
      return fromStaff ? !consentedAt.isBefore(respondedAt) : consentedAt.isAfter(respondedAt);
    }
  }

  private final VisitCustomerLinkRepository linkRepository;
  private final VisitCustomerTimeSlotRepository slotRepository;
  private final StaffCoordinationRepository staffRepository;
  private final StaffCoordinationPolicy staffPolicy;

  public VisitIntentResolver(
      VisitCustomerLinkRepository linkRepository,
      VisitCustomerTimeSlotRepository slotRepository,
      StaffCoordinationRepository staffRepository,
      StaffCoordinationPolicy staffPolicy) {
    this.linkRepository = linkRepository;
    this.slotRepository = slotRepository;
    this.staffRepository = staffRepository;
    this.staffPolicy = staffPolicy;
  }

  public CustomerTimes customerTimes(Long coordinationId, VisitCustomerLink link) {
    return staffTimes(coordinationId, lastAnswered(coordinationId))
        .orElseGet(
            () ->
                link != null && link.getResponseVersion() > 0
                    ? linkTimes(link)
                    : new CustomerTimes(
                        List.of(), link == null ? null : link.getRespondedAt(), false));
  }

  public boolean customerConsentStands(Long coordinationId, Instant consentedAt) {
    return latestCustomerTimes(coordinationId)
        .map(latest -> latest.agreedAfter(consentedAt))
        .orElse(true);
  }

  public boolean approverConsentStands(VisitApproverCondition condition, Instant consentedAt) {
    return condition.getSource() != InputSource.DIRECT
        || consentedAt.isAfter(condition.getRegisteredAt());
  }

  public Set<Long> visitsAgainstCustomer(Long officeId, Long coordinationId, List<ItemRow> visits) {
    if (!staffPolicy.enabled() || visits.isEmpty()) {
      return Set.of();
    }
    Optional<CustomerTimes> latest = latestCustomerTimes(coordinationId);
    if (latest.isEmpty()) {
      return Set.of();
    }
    List<ItemRow> outside =
        visits.stream()
            .filter(
                visit ->
                    !VisitRequestChecker.insideCustomerSlots(
                        latest.get().slots(), visit.startAt(), visit.endAt()))
            .toList();
    if (outside.isEmpty()) {
      return Set.of();
    }
    Map<Long, Instant> agreedAt = new HashMap<>();
    for (ConfirmationRow row : staffRepository.confirmationsOf(officeId, coordinationId)) {
      if (row.customerConsentedAt() != null) {
        agreedAt.put(row.scheduleItemId(), row.customerConsentedAt());
      }
    }
    return outside.stream()
        .map(ItemRow::id)
        .filter(id -> !agreedAt.containsKey(id) || !latest.get().agreedAfter(agreedAt.get(id)))
        .collect(Collectors.toSet());
  }

  private Optional<CustomerTimes> latestCustomerTimes(Long coordinationId) {
    Optional<VisitCustomerLink> answered = lastAnswered(coordinationId);
    return staffTimes(coordinationId, answered).or(() -> answered.map(this::linkTimes));
  }

  private Optional<VisitCustomerLink> lastAnswered(Long coordinationId) {
    return linkRepository.findByCoordinationIdOrderByIdDesc(coordinationId).stream()
        .filter(link -> link.getResponseVersion() > 0 && link.getRespondedAt() != null)
        .max(
            Comparator.comparing(VisitCustomerLink::getRespondedAt)
                .thenComparing(VisitCustomerLink::getId));
  }

  private Optional<CustomerTimes> staffTimes(
      Long coordinationId, Optional<VisitCustomerLink> answered) {
    if (!staffPolicy.enabled()) {
      return Optional.empty();
    }
    return staffRepository
        .latestAvailability(coordinationId)
        .filter(row -> answered.isEmpty() || row.heardAt().isAfter(answered.get().getRespondedAt()))
        .map(this::heardTimes);
  }

  private CustomerTimes heardTimes(AvailabilityRow row) {
    return new CustomerTimes(
        staffRepository.slotsOf(row.id()).stream()
            .map(slot -> new Slot(slot.startsAt(), slot.endsAt()))
            .toList(),
        row.heardAt(),
        true);
  }

  private CustomerTimes linkTimes(VisitCustomerLink link) {
    return new CustomerTimes(
        slotRepository
            .findByCustomerLinkIdAndResponseVersionOrderByStartsAtAscIdAsc(
                link.getId(), link.getResponseVersion())
            .stream()
            .map(slot -> new Slot(slot.getStartsAt(), slot.getEndsAt()))
            .toList(),
        link.getRespondedAt(),
        false);
  }
}
