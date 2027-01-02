package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.customer.service.CustomerReferenceService;
import com.sairo.be.domain.visit.dto.response.DirectVisitRecordResponses.DirectRecord;
import com.sairo.be.domain.visit.dto.response.DirectVisitRecordResponses.RecordedCustomer;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.entity.VisitCoordinationStatusHistory;
import com.sairo.be.domain.visit.repository.MembershipNameRepository;
import com.sairo.be.domain.visit.repository.StaffCoordinationRepository;
import com.sairo.be.domain.visit.repository.VisitCoordinationStatusHistoryRepository;
import com.sairo.be.global.support.TimeRules;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class DirectVisitRecordView {

  private final VisitCoordinationStatusHistoryRepository historyRepository;
  private final MembershipNameRepository nameRepository;
  private final StaffCoordinationRepository staffRepository;
  private final CustomerReferenceService customerReferences;

  public DirectVisitRecordView(
      VisitCoordinationStatusHistoryRepository historyRepository,
      MembershipNameRepository nameRepository,
      StaffCoordinationRepository staffRepository,
      CustomerReferenceService customerReferences) {
    this.historyRepository = historyRepository;
    this.nameRepository = nameRepository;
    this.staffRepository = staffRepository;
    this.customerReferences = customerReferences;
  }

  public DirectRecord of(VisitCoordination coordination) {
    if (!coordination.isDirectlyRecorded()) {
      return null;
    }
    Long recorder =
        historyRepository.findByCoordinationIdOrderByIdAsc(coordination.getId()).stream()
            .findFirst()
            .map(VisitCoordinationStatusHistory::getActorMembershipId)
            .orElse(null);
    List<Long> customerIds = new ArrayList<>();
    if (coordination.getCustomerId() != null) {
      customerIds.add(coordination.getCustomerId());
    }
    customerIds.addAll(staffRepository.companionsOf(coordination.getId()));
    Map<Long, String> names = customerReferences.names(customerIds);
    return new DirectRecord(
        recorder == null
            ? ""
            : nameRepository.displayNames(List.of(recorder)).getOrDefault(recorder, ""),
        TimeRules.toDisplayOffset(coordination.getCreatedAt()),
        false,
        false,
        customerIds.stream()
            .map(
                id ->
                    new RecordedCustomer(
                        id, names.getOrDefault(id, ""), id.equals(coordination.getCustomerId())))
            .toList());
  }
}
